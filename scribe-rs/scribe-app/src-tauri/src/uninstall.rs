// SPDX-License-Identifier: AGPL-3.0-or-later

use std::env;
use std::ffi::OsStr;
use std::fs;
use std::io::{self, Write};
use std::os::windows::ffi::OsStrExt;
use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf, Prefix};

use scribe_host::settings::Settings;

const REPARSE_POINT: u32 = 0x400;
const OPEN_DIRECTORY: u32 = 0x02000000;
const OPEN_LINK_ITSELF: u32 = 0x00200000;
const SHARE_READ_WRITE: u32 = 0x3;
const BOOKS_KEPT: &str = "Your books folder was kept";

/// Run before any webview or helper starts. Only NSIS uses this entry point.
pub fn run_if_requested() -> Option<i32> {
    let mut args = env::args_os().skip(1);
    let action = args.next();
    let action = action.as_deref().and_then(OsStr::to_str)?;
    if action != "--auloud-uninstall" && action != "--auloud-uninstall-check" {
        return None;
    }
    let result = (|| {
        let roaming = PathBuf::from(env::var_os("APPDATA")?);
        if !roaming.is_absolute() {
            return None;
        }
        if action == "--auloud-uninstall-check" {
            let install = PathBuf::from(args.next()?);
            if args.next().is_some() || !install.is_absolute() {
                return None;
            }
            let (configured, mut workspace) = read_workspace(&roaming);
            if configured.is_none() && workspace.is_none() {
                // For stock app-file removal use the same default as Scribe
                // when settings are invalid. App-data cleanup still keeps them.
                workspace = workspace_location(&Settings::defaulted().workspace);
            }
            return Some(i32::from(
                check_install_directory(&install, workspace.as_deref(), configured.as_deref())
                    .is_err(),
            ));
        }
        let delete_data = match args.next().as_deref().and_then(OsStr::to_str) {
            Some("0" | "") => false,
            Some("1") => true,
            _ => return None,
        };
        let output = PathBuf::from(args.next()?);
        if args.next().is_some() || !output.is_absolute() {
            return None;
        }
        let local = PathBuf::from(env::var_os("LOCALAPPDATA")?);
        if !local.is_absolute() {
            return None;
        }
        let mut output = fs::File::create_new(output).ok()?;
        let message = cleanup(&roaming, &local, delete_data);
        for unit in message.encode_utf16() {
            output.write_all(&unit.to_le_bytes()).ok()?;
        }
        Some(0)
    })();
    Some(result.unwrap_or(1))
}

fn read_workspace(roaming: &Path) -> (Option<PathBuf>, Option<PathBuf>) {
    let settings_path = roaming.join("Auloud").join("scribe-ui.settings");
    let saved = fs::read_to_string(&settings_path);
    let configured = saved
        .as_deref()
        .ok()
        .and_then(Settings::parse)
        .map(|settings| settings.workspace);
    let location = configured
        .clone()
        .or_else(|| {
            let missing = |error: &io::Error| error.kind() == io::ErrorKind::NotFound;
            if saved.as_ref().is_err_and(missing)
                && fs::symlink_metadata(settings_path)
                    .as_ref()
                    .is_err_and(missing)
            {
                Some(Settings::defaulted().workspace)
            } else {
                None
            }
        })
        .and_then(|path| workspace_location(&path));
    (configured, location)
}

fn cleanup(roaming: &Path, local: &Path, delete_data: bool) -> String {
    let (configured, workspace) = read_workspace(roaming);
    let message = configured.as_ref().map_or_else(
        || BOOKS_KEPT.to_owned(),
        |workspace| {
            let path = workspace.to_string_lossy();
            if path.encode_utf16().count() <= 900 && !path.contains(['\r', '\n', '\0']) {
                format!("{BOOKS_KEPT}: {path}")
            } else {
                BOOKS_KEPT.to_owned()
            }
        },
    );

    let mut kept = false;
    let always: [(&Path, &[&str]); 2] = [
        (local, &["Auloud", "gpu-overlay"]),
        (local, &["Auloud", "gpu-overlay.partial"]),
    ];
    let optional: [(&Path, &[&str]); 2] = [(roaming, &["Auloud"]), (local, &["Auloud", "logs"])];
    for (root, names) in always
        .into_iter()
        .chain(optional.into_iter().filter(|_| delete_data))
    {
        if clean_directory(root, names, workspace.as_deref()).is_err() {
            kept = true;
        }
    }
    if kept {
        format!("{message}. Some app data could not be safely removed.")
    } else {
        message
    }
}

fn workspace_location(path: &Path) -> Option<PathBuf> {
    if !path.is_absolute() {
        return None;
    }
    let resolved = match path.canonicalize() {
        Ok(path) => Some(path),
        // A new workspace can be absent. Its existing parent still locates it,
        // provided the workspace itself is not a dangling link.
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            if fs::symlink_metadata(path).is_err_and(|err| err.kind() == io::ErrorKind::NotFound) {
                Some(path.parent()?.canonicalize().ok()?.join(path.file_name()?))
            } else {
                None
            }
        }
        Err(_) => None,
    }?;
    is_local_disk_path(&resolved).then_some(resolved)
}

fn is_local_disk_path(path: &Path) -> bool {
    matches!(
        path.components().next(),
        Some(Component::Prefix(prefix)) if matches!(prefix.kind(), Prefix::VerbatimDisk(_))
    )
}

fn clean_directory(root: &Path, names: &[&str], workspace: Option<&Path>) -> io::Result<()> {
    let Some(target) = plain_directory(root, names)? else {
        return Ok(());
    };
    let workspace = workspace.ok_or_else(|| io::Error::other("workspace location is unknown"))?;
    let _ancestors = hold_ancestors(&root.canonicalize()?, &target)?;
    let resolved = target.canonicalize()?;
    if !contains(&resolved, &target)
        || !contains(&target, &resolved)
        || overlaps(&resolved, workspace)
    {
        return Err(io::Error::other("cleanup path could overlap the workspace"));
    }
    check_contents(&target, true, None)?;
    fs::remove_dir_all(target)
}

fn hold_ancestors(root: &Path, target: &Path) -> io::Result<Vec<fs::File>> {
    if !target.parent().is_some_and(|parent| contains(root, parent)) {
        return Err(io::Error::other("app-data root changed during cleanup"));
    }
    let ancestors: Vec<_> = target
        .ancestors()
        .skip(1)
        .take_while(|path| contains(root, path))
        .collect();
    // Keep the directory names anchored through removal. Opening a child with
    // OPEN_REPARSE_POINT alone does not prevent a swapped ancestor junction.
    ancestors
        .into_iter()
        .rev()
        .map(|ancestor| {
            let handle = fs::OpenOptions::new()
                .read(true)
                .share_mode(SHARE_READ_WRITE)
                .custom_flags(OPEN_DIRECTORY | OPEN_LINK_ITSELF)
                .open(ancestor)?;
            if handle.metadata()?.file_attributes() & REPARSE_POINT != 0 {
                return Err(io::Error::other("cleanup ancestor is a reparse point"));
            }
            Ok(handle)
        })
        .collect()
}

fn check_install_directory(
    install: &Path,
    workspace: Option<&Path>,
    configured: Option<&Path>,
) -> io::Result<()> {
    let resolved = install.canonicalize()?;
    if !is_local_disk_path(&resolved)
        || is_reparse_point(&fs::symlink_metadata(install)?)
        || workspace.is_some_and(|workspace| overlaps(workspace, &resolved))
    {
        return Err(io::Error::other(
            "install directory cannot be safely removed",
        ));
    }
    let relative_name = if workspace.is_none() {
        // A relative workspace could resolve from any working directory.
        // A disjoint final directory name rules out the whole install tree.
        let name = configured
            .and_then(relative_workspace_name)
            .ok_or_else(|| io::Error::other("workspace location is unknown"))?;
        if resolved
            .ancestors()
            .filter_map(Path::file_name)
            .any(|installed| same_component(name, installed))
        {
            return Err(io::Error::other(
                "relative workspace may be the install directory",
            ));
        }
        Some(name)
    } else {
        None
    };
    check_contents(&resolved, false, relative_name)
}

fn relative_workspace_name(path: &Path) -> Option<&OsStr> {
    let name = path.file_name()?;
    let text = name.to_str()?;
    (path
        .components()
        .all(|part| matches!(part, Component::Normal(_)))
        && !text.ends_with(['.', ' '])
        && !text.contains(['~', ':']))
    .then_some(name)
}

fn is_reparse_point(metadata: &fs::Metadata) -> bool {
    metadata.file_attributes() & REPARSE_POINT != 0
}

fn check_contents(
    directory: &Path,
    preserve_old_books: bool,
    relative_name: Option<&OsStr>,
) -> io::Result<()> {
    for child in fs::read_dir(directory)? {
        let child = child?;
        let path = child.path();
        let meta = fs::symlink_metadata(&path)?;
        let name = child.file_name();
        // A different workspace may have been used here before this one.
        let workspace_dir = meta.is_dir()
            && [".scribe", "bundles", "models"]
                .iter()
                .any(|marker| name.eq_ignore_ascii_case(marker));
        let ebook = path
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("epub") || ext.eq_ignore_ascii_case("pdf"));
        if is_reparse_point(&meta)
            || (preserve_old_books && (workspace_dir || ebook))
            || (meta.is_dir() && relative_name.is_some_and(|part| same_component(part, &name)))
        {
            return Err(io::Error::other(
                "cleanup directory contains a link or book data",
            ));
        }
        if meta.is_dir() {
            check_contents(&path, preserve_old_books, relative_name)?;
        }
    }
    Ok(())
}

fn same_component(left: &OsStr, right: &OsStr) -> bool {
    #[link(name = "kernel32")]
    extern "system" {
        fn CompareStringOrdinal(
            left: *const u16,
            left_len: i32,
            right: *const u16,
            right_len: i32,
            ignore_case: i32,
        ) -> i32;
    }

    let left: Vec<_> = left.encode_wide().collect();
    let right: Vec<_> = right.encode_wide().collect();
    // The slices are live for the call and Windows paths fit in an i32 length.
    unsafe {
        CompareStringOrdinal(
            left.as_ptr(),
            left.len() as i32,
            right.as_ptr(),
            right.len() as i32,
            1,
        ) == 2
    }
}

fn contains(parent: &Path, child: &Path) -> bool {
    let mut child = child.components();
    parent.components().all(|part| {
        child
            .next()
            .is_some_and(|other| same_component(part.as_os_str(), other.as_os_str()))
    })
}

fn overlaps(left: &Path, right: &Path) -> bool {
    contains(left, right) || contains(right, left)
}

/// Check every component below the Windows app-data root before resolving it.
/// A junction at any component can make a fixed cleanup path point elsewhere.
fn plain_directory(root: &Path, components: &[&str]) -> io::Result<Option<PathBuf>> {
    let mut path = root.canonicalize()?;
    if !is_local_disk_path(&path) {
        return Err(io::Error::other("cleanup root is not a local disk path"));
    }
    for name in components {
        path.push(name);
        match fs::symlink_metadata(&path) {
            Ok(meta) if meta.is_dir() && !is_reparse_point(&meta) => (),
            Ok(_) => return Err(io::Error::other("cleanup path is not a regular directory")),
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(error) => return Err(error),
        }
    }
    Ok(Some(path))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn workspace_overlap_uses_windows_case_rules_and_directory_boundaries() {
        let target = Path::new(r"C:\Users\Reader\Auloud\Logs");
        assert!(overlaps(target, Path::new(r"c:\users\reader\AULOUD\logs")));
        assert!(overlaps(
            target,
            Path::new(r"C:\Users\Reader\Auloud\Logs\Books")
        ));
        assert!(overlaps(target, Path::new(r"C:\Users\Reader\Auloud")));
        assert!(!overlaps(
            target,
            Path::new(r"C:\Users\Reader\Auloud\Logs Archive")
        ));
    }

    #[test]
    fn cleanup_path_must_be_a_directory_below_the_known_root() -> io::Result<()> {
        let root = std::env::temp_dir().join(format!("scribe-in4-{}", std::process::id()));
        fs::create_dir_all(root.join("Auloud"))?;
        assert_eq!(plain_directory(&root, &["Auloud", "logs"])?, None);
        fs::write(root.join("Auloud/logs"), b"not a directory")?;
        assert!(plain_directory(&root, &["Auloud", "logs"]).is_err());
        fs::remove_file(root.join("Auloud/logs"))?;
        fs::create_dir(root.join("Auloud/logs"))?;
        assert_eq!(
            plain_directory(&root, &["Auloud", "logs"])?,
            Some(root.canonicalize()?.join("Auloud").join("logs"))
        );
        fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn protects_empty_workspaces_before_stock_uninstall_runs() -> io::Result<()> {
        let (root, _, _) = fixture("install-overlap")?;
        let install = root.join("Install");
        let nested = install.join("Books");
        let outside = root.join("Books");
        fs::create_dir_all(&nested)?;
        fs::create_dir_all(&outside)?;
        assert!(check_install_directory(&install, Some(&nested.canonicalize()?), None).is_err());
        assert!(check_install_directory(&install, Some(&root.canonicalize()?), None).is_err());
        assert!(check_install_directory(&install, None, None).is_err());
        assert!(check_install_directory(&install, None, Some(Path::new("Books"))).is_err());
        let ancestor = root.file_name().expect("fixture name");
        assert!(check_install_directory(&install, None, Some(Path::new(ancestor))).is_err());
        check_install_directory(&install, None, Some(Path::new("Reading")))?;
        check_install_directory(&install, Some(&outside.canonicalize()?), None)?;
        fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn holds_cleanup_ancestors_against_renames() -> io::Result<()> {
        let (root, _, local) = fixture("lock")?;
        let parent = local.join("Auloud");
        let moved = local.join("Moved");
        assert!(hold_ancestors(&parent.join("logs"), &parent).is_err());
        assert!(hold_ancestors(&parent, &parent).is_err());
        let locks = hold_ancestors(&local.canonicalize()?, &parent.join("logs").canonicalize()?)?;
        assert!(fs::rename(&parent, &moved).is_err());
        drop(locks);
        fs::rename(&parent, &moved)?;
        fs::remove_dir_all(root)?;
        Ok(())
    }

    fn fixture(name: &str) -> io::Result<(PathBuf, PathBuf, PathBuf)> {
        let root = std::env::temp_dir().join(format!("scribe-in4-{}-{name}", std::process::id()));
        let roaming = root.join("Roaming");
        let local = root.join("Local");
        fs::create_dir_all(roaming.join("Auloud"))?;
        for folder in ["gpu-overlay", "gpu-overlay.partial", "logs"] {
            fs::create_dir_all(local.join("Auloud").join(folder))?;
            fs::write(
                local.join("Auloud").join(folder).join("runtime.bin"),
                b"data",
            )?;
        }
        Ok((root, roaming, local))
    }

    fn save_workspace(roaming: &Path, workspace: &Path) -> io::Result<()> {
        Settings {
            workspace: workspace.to_owned(),
            device: "auto".to_owned(),
            helper_path: None,
        }
        .save_to(&roaming.join("Auloud/scribe-ui.settings"))
    }

    #[test]
    fn checkbox_only_controls_settings_and_logs() -> io::Result<()> {
        for (label, selected) in [("unchecked", false), ("checked", true)] {
            let (root, roaming, local) = fixture(label)?;
            let books = root.join("Books");
            fs::create_dir_all(&books)?;
            fs::write(books.join("sample.epub"), b"book")?;
            save_workspace(&roaming, &books)?;

            let message = cleanup(&roaming, &local, selected);

            assert_eq!(message, format!("{BOOKS_KEPT}: {}", books.display()));
            assert!(!local.join("Auloud/gpu-overlay").exists());
            assert!(!local.join("Auloud/gpu-overlay.partial").exists());
            assert_eq!(
                roaming.join("Auloud/scribe-ui.settings").exists(),
                !selected
            );
            assert_eq!(local.join("Auloud/logs").exists(), !selected);
            assert!(books.join("sample.epub").exists());
            fs::remove_dir_all(root)?;
        }
        Ok(())
    }

    #[test]
    fn preserves_overlapping_and_former_workspaces() -> io::Result<()> {
        let (root, roaming, local) = fixture("overlap")?;
        let books = local.join("Auloud/gpu-overlay/Books");
        let old = roaming.join("Auloud/Old Books");
        fs::create_dir_all(&books)?;
        fs::create_dir_all(&old)?;
        fs::write(old.join("sample.EPUB"), b"old book")?;
        save_workspace(&roaming, &books)?;

        let message = cleanup(&roaming, &local, true);

        assert!(books.is_dir());
        assert!(old.join("sample.EPUB").is_file());
        assert!(!local.join("Auloud/gpu-overlay.partial").exists());
        assert!(!local.join("Auloud/logs").exists());
        assert!(message.contains("could not be safely removed"));
        fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn unreadable_settings_content_keeps_all_present_targets() -> io::Result<()> {
        let (root, roaming, local) = fixture("corrupt")?;
        fs::write(roaming.join("Auloud/scribe-ui.settings"), [0xff])?;

        let message = cleanup(&roaming, &local, true);

        assert!(message.starts_with(BOOKS_KEPT));
        assert!(roaming.join("Auloud").is_dir());
        assert!(local.join("Auloud/gpu-overlay").is_dir());
        assert!(local.join("Auloud/gpu-overlay.partial").is_dir());
        assert!(local.join("Auloud/logs").is_dir());
        fs::remove_dir_all(root)?;
        Ok(())
    }

    #[test]
    fn preserves_junctions_into_and_out_of_cleanup_folders() -> io::Result<()> {
        fn junction(link: &Path, target: &Path) -> io::Result<()> {
            let result = std::process::Command::new("powershell.exe")
                .args([
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    "$ErrorActionPreference = 'Stop'; New-Item -ItemType Junction -Path $env:IN4_TEST_LINK -Target $env:IN4_TEST_TARGET | Out-Null",
                ])
                .env("IN4_TEST_LINK", link)
                .env("IN4_TEST_TARGET", target)
                .status()?;
            assert!(result.success(), "could not create isolated test junction");
            Ok(())
        }

        let (root, roaming, local) = fixture("junctions")?;
        let inside = local.join("Auloud/gpu-overlay/Books");
        let alias = root.join("Book Alias");
        let outside = root.join("Other Books");
        let link_from_logs = local.join("Auloud/logs/Other Books");
        fs::create_dir_all(&inside)?;
        fs::create_dir_all(&outside)?;
        fs::write(outside.join("sample.epub"), b"book")?;
        junction(&alias, &inside)?;
        junction(&link_from_logs, &outside)?;
        save_workspace(&roaming, &alias)?;
        assert!(check_install_directory(
            &local.join("Auloud/logs"),
            Some(&inside.canonicalize()?),
            None
        )
        .is_err());

        let message = cleanup(&roaming, &local, true);

        assert!(inside.is_dir());
        assert!(alias.is_dir());
        assert!(link_from_logs.join("sample.epub").is_file());
        assert!(!local.join("Auloud/gpu-overlay.partial").exists());
        assert!(!roaming.join("Auloud").exists());
        assert!(message.contains("could not be safely removed"));
        fs::remove_dir_all(root)?;
        Ok(())
    }
}
