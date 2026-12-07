# SignPath Foundation application

Application deferred by the owner. The draft below is ready to use when [IN8 resumes](plans/V4-Installer.md#in8-signpath-foundation-application-pack-routine-haiku-prepares-owner-applies).

Auloud seeks Windows signing for the x64 Tauri NSIS installer and the first-party Scribe executable. The repository and signing approver are under the [Zyxavy GitHub account](https://github.com/Zyxavy). The Android APKs use the separate [Player signing process](ReleaseSigning.md).

## Eligibility and evidence

| SignPath requirement | Auloud evidence or action |
| --- | --- |
| Actively maintained and documented | Auloud develops in a public repository. Its home page describes the two apps, and its release pages describe the available downloads. [Repository](https://github.com/Zyxavy/Auloud) · [Releases](https://github.com/Zyxavy/Auloud/releases) |
| Already released in the requested format | The v3.0.0 Scribe release contains portable Windows ZIPs. The Tauri NSIS installer has been built and rehearsed locally. Publish the unsigned installer through IN7 before applying unless the Foundation confirms that the portable release qualifies. [Published Scribe release](https://github.com/Zyxavy/Auloud/releases/tag/v3.0.0) · [Release checklist](release.md) · [Build and test evidence](test-log.md) |
| Open-source project and eligible contents | The project licenses are listed below. The Windows installer contains the open-source CPU helper and includes its notices and source offer. The installer can fetch WebView2 from Microsoft if it is missing. Scribe downloads the optional NVIDIA packages after the user opts in. Ask the Foundation about the bootstrapper and CUDA boundary. [Licenses and dependencies](08-Licenses.md) |
| Software behavior and complaints | Auloud's features cover book conversion, playback, and local transfer. Use the release checklist to review the shipped files and investigate any signing-policy complaints with the Foundation. [Project overview](../README.md) · [Foundation terms](https://signpath.org/terms) |
| Project ownership and signing roles | Zyxavy is the proposed committer, reviewer, and approver. The owner confirms the role assignments and enables multifactor authentication on GitHub and SignPath before onboarding. The approver reviews each signing request manually. [Code signing policy](../README.md#code-signing-policy) |
| Verifiable builds and first-party signing | Build from the public source on GitHub-hosted Windows runners after acceptance. Submit a GitHub workflow artifact through SignPath's trusted build connector. Limit the signing configuration to approved first-party Windows artifacts. Third-party binaries retain their upstream signatures, where present. [GitHub connector](https://docs.signpath.io/trusted-build-systems/github) · [Artifact configuration](https://docs.signpath.io/artifact-configuration/) |
| Signed file metadata | The rehearsed installer and Scribe executable both report `Auloud Scribe` as the product name and `0.1.0` as the product version. Set SignPath's restrictions to enforce the product name and the same product version across artifacts in each signed release. [Tauri configuration](../scribe-rs/scribe-app/src-tauri/tauri.conf.json) · [Foundation terms](https://signpath.org/terms) |
| Uninstall and system changes | Windows setup installs per user and provides an uninstaller. The uninstaller preserves the book workspace, shows the path when available, and offers a choice about removing settings and logs. Both removal options passed on the Windows development PC. Describe the WebView2 download in the release notes. [Uninstall tests](test-log.md#2026-12-07-in4-windows-uninstall-data-rules) · [Release notes template](release.md#release-notes-template) |
| Public policy and privacy disclosure | The home page explains signing roles, network use, and third-party privacy policies. The release notes template links to it. After approval, update the attribution to credit SignPath.io for free code signing and SignPath Foundation for the certificate. [Code signing policy](../README.md#code-signing-policy) · [Release notes template](release.md#release-notes-template) |

The [Foundation terms](https://signpath.org/terms) govern eligibility. The repository owner confirms the application facts, agrees to the terms, and submits through the [Foundation application form](https://signpath.org/apply.html).

## Licenses by component

| Component | License |
| --- | --- |
| Scribe Windows app and Python helper | [AGPL-3.0-or-later](../scribe/LICENSE) |
| Player `core` APK | [Apache-2.0](../player/LICENSE) |
| Player `full` APK | [GPL-3.0](../player/LICENSE.full) |

Both APKs are free public builds. The full flavor adds the sherpa-onnx speech runtime, which includes statically linked GPL espeak-ng. See the [component license inventory](08-Licenses.md) and the [OSI license list](https://opensource.org/licenses).

## Draft for SignPath

> Auloud renders EPUBs into multi-voice audiobooks on Windows and plays them with read-along text on Android. The source is public at https://github.com/Zyxavy/Auloud and downloads are at https://github.com/Zyxavy/Auloud/releases. We are seeking signing for the Tauri x64 NSIS installer and the Auloud Scribe executable. Our current public Windows release uses portable ZIPs. Does that satisfy your prior-release requirement, or should we publish an unsigned NSIS release before applying?
>
> Scribe is AGPL-3.0-or-later. The Android Player ships two free builds from the same repository. Core is Apache-2.0. Full is GPL-3.0 because its bundled speech runtime includes statically linked GPL espeak-ng. We do not offer either flavor under a separate commercial license. Android APK signing is outside this application. Does this flavor split count as commercial dual-licensing under your terms?
>
> The proposed Windows installer ships a CPU helper and upstream open-source binaries. It downloads Microsoft's Evergreen WebView2 bootstrapper if the system runtime is missing. NVIDIA CUDA and cuDNN are separate opt-in downloads after installation. Does that setup meet your package requirements? For NSIS, should we submit the Scribe executable for signing before bundling, then submit the installer separately?

Once the matching unsigned release is public or the Foundation confirms the portable release is sufficient, include that release URL and the public [Code signing policy](https://github.com/Zyxavy/Auloud#code-signing-policy) in the application. Record the response in the [installer plan](plans/V4-Installer.md). Add the signing workflow after acceptance.
