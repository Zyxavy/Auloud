# Auloud Scribe - turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Cast snapshots and atomic changes shared by the helper and CLI."""

import copy
import hashlib
import os
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import yaml

from draft_store import read_script
from lock import CAST_COMMAND, WorkLockError, acquire_work_lock
from workspace import book_dir, job_snapshots, safe_join
from text.dialogue_cast import iter_draft_quotes
from text.cast import (
    ALIASES_KEY,
    CHARACTERS_KEY,
    FIRST_PERSON_KEY,
    NARRATOR,
    OVERRIDES_KEY,
    DEFAULT_FEMALE_KEY,
    DEFAULT_MALE_KEY,
    validate_cast,
)

CAST_FILENAME = "cast.yaml"


class CastPatchError(ValueError):
    """A patch op (or full replace) failed validation; already shaped."""

    def __init__(self, file: str, rule: str, message: str) -> None:
        super().__init__(f"{file}: {rule}: {message}")
        self.file = file
        self.rule = rule
        self.message = message

    def shaped(self) -> dict[str, str]:
        """``{file, rule, message}`` body for the API layer."""
        return {"file": self.file, "rule": self.rule, "message": self.message}


class CastConflictError(Exception):
    """A stale mtime or content revision. Carries the current state."""

    def __init__(
        self, current_mtime: float, current_cast: dict[str, Any], expected: float | str
    ) -> None:
        super().__init__(
            f"cast.yaml: conflict: file changed on disk "
            f"(expected {expected!r}, current mtime {current_mtime!r})"
        )
        self.current_mtime = current_mtime
        self.current_cast = current_cast
        self.expected = expected


def split_shaped(text: str, fallback_file: str, fallback_rule: str) -> dict[str, str]:
    """Split ``file: rule: message`` into the error shape (best effort).

    Mirrors the app-layer splitter so pure-module results rejoin verbatim:
    ``f"{file}: {rule}: {message}"`` is the :func:`validate_cast` string
    exactly (e.g. ``cast.yaml: characters.Alice.voice: unknown voice ...``).
    """
    parts = str(text).split(": ", 2)
    if len(parts) == 3:
        return {
            "file": parts[0] or fallback_file,
            "rule": parts[1] or fallback_rule,
            "message": parts[2],
        }
    if len(parts) == 2:
        return {"file": parts[0] or fallback_file, "rule": fallback_rule, "message": parts[1]}
    return {"file": fallback_file, "rule": fallback_rule, "message": str(text)}


def shaped_validation_errors(
    cast: dict[str, Any], *, source: str = "cast.yaml"
) -> list[dict[str, str]]:
    """Validate ``cast``; errors shaped ``{file, rule, message}`` (verbatim)."""
    return [split_shaped(e, source, "cast") for e in validate_cast(cast, source=source)]


def detect_comments(raw: str) -> bool:
    """Heuristic ``#``-comment detector for the save warning (loud, cheap).

    True when any line's first non-space character is ``#``. Trailing
    end-of-line comments are deliberately NOT detected (telling those apart
    from ``#`` inside quoted strings needs a real parser); the banner says
    comments, and full-line comments are the hand-annotation style that
    matters.
    """
    for line in str(raw).splitlines():
        if line.lstrip().startswith("#"):
            return True
    return False


@dataclass(frozen=True)
class CastState:
    cast: dict[str, Any]
    mtime: float
    has_comments: bool
    revision: str


def cast_state(work_dir: Path | str) -> CastState:
    """Read content and metadata from the same open file.

    :raises FileNotFoundError: no ``cast.yaml`` (draft first).
    :raises CastPatchError: unreadable/invalid YAML (rule ``unreadable``).
    """
    path = safe_join(work_dir, CAST_FILENAME)
    if not path.is_file():
        raise FileNotFoundError(f"{CAST_FILENAME}: cast-not-found: no cast yet (draft first)")
    try:
        with path.open("rb") as stream:
            raw = stream.read()
            mtime = os.fstat(stream.fileno()).st_mtime
    except OSError as exc:
        raise CastPatchError(
            CAST_FILENAME, "unreadable", f"{CAST_FILENAME}: unreadable: {exc}"
        ) from exc
    try:
        data = yaml.safe_load(raw)
    except Exception as exc:
        raise CastPatchError(
            CAST_FILENAME, "unreadable", f"{CAST_FILENAME}: unreadable: {exc}"
        ) from exc
    if not isinstance(data, dict):
        raise CastPatchError(
            CAST_FILENAME,
            "unreadable",
            f"{CAST_FILENAME}: cast: must be a mapping (got {type(data).__name__})",
        )
    return CastState(
        data, mtime, detect_comments(raw.decode("utf-8")), hashlib.sha256(raw).hexdigest()
    )


def read_cast_state(work_dir: Path | str) -> tuple[dict[str, Any], float, bool]:
    state = cast_state(work_dir)
    return state.cast, state.mtime, state.has_comments


def _require_mapping(op: Any, name: str) -> dict[str, Any]:
    if not isinstance(op, dict):
        raise CastPatchError("cast.yaml", "bad-op", f"op must be a mapping (got {op!r})")
    if op.get("op") != name:
        raise CastPatchError(
            "cast.yaml", "bad-op", f"unknown op {op.get('op')!r} (expected {name!r})"
        )
    return op


def _known_speakers(cast: dict[str, Any]) -> set[str]:
    """Names a ``first_person``/override speaker may point at (mirrors validate)."""
    characters = cast.get(CHARACTERS_KEY)
    characters = characters if isinstance(characters, dict) else {}
    aliases = cast.get(ALIASES_KEY)
    aliases = aliases if isinstance(aliases, dict) else {}
    known = {NARRATOR} | {k for k in characters if isinstance(k, str)}
    for surfaces in aliases.values():
        if isinstance(surfaces, list):
            known.update(s for s in surfaces if isinstance(s, str))
    return known


def _character_entry(cast: dict[str, Any], character: str) -> dict[str, Any]:
    """Mutable character/narrator/generic entry, or raise (never invent one)."""
    if character == NARRATOR:
        entry = cast.get(NARRATOR)
    elif character in (DEFAULT_FEMALE_KEY, DEFAULT_MALE_KEY):
        entry = cast.get(character)
    else:
        characters = cast.get(CHARACTERS_KEY)
        entry = characters.get(character) if isinstance(characters, dict) else None
    if not isinstance(entry, dict):
        raise CastPatchError(
            "cast.yaml",
            f"characters.{character}",
            f"unknown character {character!r} "
            "(add it to characters by hand, or promote a minor voice, first)",
        )
    return entry


def _apply_set_voice(cast: dict[str, Any], op: dict[str, Any]) -> None:
    character = op.get("character")
    voice = op.get("voice")
    engine = op.get("engine")
    if not isinstance(character, str) or not character.strip():
        raise CastPatchError(
            "cast.yaml", "bad-op", "set_voice needs {character: non-empty string, voice: ...}"
        )
    if not isinstance(voice, str) or not voice.strip():
        raise CastPatchError(
            "cast.yaml",
            f"characters.{character}.voice",
            f"voice must be a non-empty string (got {voice!r})",
        )
    entry = _character_entry(cast, character)
    entry["voice"] = voice
    if engine is not None:
        from text.cast import SUPPORTED_ENGINES

        if not isinstance(engine, str) or engine.strip() not in SUPPORTED_ENGINES:
            raise CastPatchError(
                "cast.yaml",
                f"characters.{character}.engine",
                f"engine must be one of {list(SUPPORTED_ENGINES)} (got {engine!r})",
            )
        entry["engine"] = engine.strip()


def _apply_set_speed(cast: dict[str, Any], op: dict[str, Any]) -> None:
    import math

    character = op.get("character")
    speed = op.get("speed")
    if not isinstance(character, str) or not character.strip():
        raise CastPatchError(
            "cast.yaml", "bad-op", "set_speed needs {character: non-empty string, speed: ...}"
        )
    if (
        not isinstance(speed, (int, float))
        or isinstance(speed, bool)
        or not math.isfinite(float(speed))
        or float(speed) <= 0
    ):
        raise CastPatchError(
            "cast.yaml",
            f"characters.{character}.speed",
            f"speed must be a number above 0 (got {speed!r})",
        )
    _character_entry(cast, character)["speed"] = float(speed)


def _apply_set_first_person(cast: dict[str, Any], op: dict[str, Any]) -> None:
    value = op.get("value")
    if not isinstance(value, str) or not value.strip():
        raise CastPatchError(
            "cast.yaml", "bad-op", "set_first_person needs {value: character, alias or 'narrator'}"
        )
    if value not in _known_speakers(cast):
        raise CastPatchError(
            "cast.yaml",
            "first_person",
            f"must name 'narrator' or a character/alias (got {value!r})",
        )
    cast[FIRST_PERSON_KEY] = value


def _check_override_ids(chapter: Any, block: Any, quote: Any) -> tuple[int, int, int]:
    """Validate a quote-key triple with the CLI's range rules (verbatim)."""
    for key, value, minimum in (
        ("chapter", chapter, 1),
        ("block", block, 0),
        ("quote", quote, 1),
    ):
        if not isinstance(value, int) or isinstance(value, bool) or value < minimum:
            tail = ">= 0" if key == "block" else ">= 1"
            raise CastPatchError(
                "cast.yaml",
                "bad-op",
                f"add_override: {key} must be an int {tail} (got {value!r})",
            )
    return chapter, block, quote


def _apply_add_override(cast: dict[str, Any], op: dict[str, Any]) -> None:
    speaker = op.get("speaker")
    if not isinstance(speaker, str) or not speaker.strip():
        raise CastPatchError(
            "cast.yaml", "bad-op", "add_override needs {speaker: ...} plus a quote key or match"
        )
    has_key = any(k in op for k in ("chapter", "block", "quote"))
    has_match = "match" in op
    if has_key and has_match:
        raise CastPatchError(
            "cast.yaml",
            "bad-op",
            "add_override combines the quote-key and text-match forms (use one or the other)",
        )
    if has_key:
        chapter, block, quote = _check_override_ids(
            op.get("chapter"), op.get("block"), op.get("quote")
        )
        entry: dict[str, Any] = {
            "chapter": chapter,
            "block": block,
            "quote": quote,
            "speaker": speaker,
        }
    elif has_match:
        import re as _re

        pattern = op.get("match")
        if not isinstance(pattern, str) or not pattern:
            raise CastPatchError(
                "cast.yaml", "bad-op", "add_override: match must be a non-empty regex"
            )
        try:
            _re.compile(pattern)
        except _re.error as exc:
            raise CastPatchError(
                "cast.yaml", "bad-op", f"add_override: match: bad regex ({exc})"
            ) from exc
        entry = {"match": pattern, "speaker": speaker}
    else:
        raise CastPatchError(
            "cast.yaml",
            "bad-op",
            "add_override needs chapter+block+quote+speaker, or match+speaker",
        )
    overrides = cast.get(OVERRIDES_KEY)
    if not isinstance(overrides, list):
        overrides = cast[OVERRIDES_KEY] = []
    if has_key:
        for existing in overrides:
            if isinstance(existing, dict) and all(
                existing.get(field) == entry[field] for field in ("chapter", "block", "quote")
            ):
                existing["speaker"] = speaker
                return
    overrides.append(entry)


def _apply_remove_override(cast: dict[str, Any], op: dict[str, Any]) -> None:
    overrides = cast.get(OVERRIDES_KEY)
    overrides = overrides if isinstance(overrides, list) else []
    if "index" in op:
        index = op.get("index")
        if not isinstance(index, int) or isinstance(index, bool):
            raise CastPatchError(
                "cast.yaml", "bad-op", f"remove_override: index must be an int (got {index!r})"
            )
        if not 0 <= index < len(overrides):
            raise CastPatchError(
                "cast.yaml",
                "override-not-found",
                f"remove_override: index {index} out of range (0..{len(overrides) - 1})",
            )
        del overrides[index]
        cast[OVERRIDES_KEY] = overrides
        return
    has_key = any(k in op for k in ("chapter", "block", "quote"))
    has_match = "match" in op
    if has_key and ("chapter" not in op or "block" not in op or "quote" not in op):
        raise CastPatchError(
            "cast.yaml",
            "bad-op",
            "remove_override by key needs chapter+block+quote (or index, or match)",
        )
    for pos, entry in enumerate(overrides):
        if not isinstance(entry, dict):
            continue
        if has_key:
            if (
                entry.get("chapter") == op.get("chapter")
                and entry.get("block") == op.get("block")
                and entry.get("quote") == op.get("quote")
            ):
                del overrides[pos]
                cast[OVERRIDES_KEY] = overrides
                return
        elif has_match:
            if entry.get("match") == op.get("match") and "match" in entry:
                del overrides[pos]
                cast[OVERRIDES_KEY] = overrides
                return
    raise CastPatchError(
        "cast.yaml",
        "override-not-found",
        "remove_override: no override matches (nothing removed)",
    )


def _apply_add_character(cast, op):
    from text.cast import RESERVED_NAMES, SUPPORTED_ENGINES
    from text.speakers import normalize_name

    name = op.get("character")
    aliases = op.get("aliases", [])
    if (
        op.keys() - {"op", "character", "aliases", "voice", "engine", "speed"}
        or not isinstance(aliases, list)
        or ("engine" in op and op["engine"] not in tuple(SUPPORTED_ENGINES))
    ):
        raise CastPatchError(CAST_FILENAME, "bad-op", "Invalid add_character fields")
    taken = {normalize_name(s) for s in _known_speakers(cast) | RESERVED_NAMES | {"i", "unknown"}}
    for surface in [name, *aliases]:
        key = normalize_name(surface) if isinstance(surface, str) else ""
        if not key or key in taken or surface != surface.strip():
            raise CastPatchError(
                CAST_FILENAME, "bad-op", f"Invalid, reserved or duplicate name {surface!r}"
            )
        taken.add(key)
    characters = cast.setdefault(CHARACTERS_KEY, {})
    if not isinstance(characters, dict) or (
        aliases and not isinstance(cast.get(ALIASES_KEY, {}), dict)
    ):
        raise CastPatchError(CAST_FILENAME, "bad-op", "Invalid characters or aliases mapping")
    import re

    if not isinstance(op.get("voice"), str) or not re.fullmatch(
        r"[A-Za-z0-9][A-Za-z0-9_-]*", op["voice"]
    ):
        raise CastPatchError(CAST_FILENAME, "bad-op", "Invalid voice ID")
    characters[name] = {}
    _apply_set_voice(cast, op)
    _apply_set_speed(cast, {"character": name, "speed": op.get("speed", 1.0)})
    if aliases:
        cast.setdefault(ALIASES_KEY, {})[name] = aliases.copy()


_OP_HANDLERS = {
    "add_character": _apply_add_character,
    "set_voice": _apply_set_voice,
    "set_speed": _apply_set_speed,
    "set_first_person": _apply_set_first_person,
    "add_override": _apply_add_override,
    "remove_override": _apply_remove_override,
}


def apply_ops(cast: dict[str, Any], ops: list[Any]) -> dict[str, Any]:
    """Apply ``ops`` to a deep copy of ``cast``; return the new cast.

    Pure (the input is never mutated). Structural op errors raise
    :class:`CastPatchError` immediately. Semantic errors (unknown speaker,
    bad voice/speed values) surface when the caller runs
    :func:`shaped_validation_errors` on the result. The wording is then the
    CLI's verbatim, not a paraphrase. Callers that need fail-fast per-op
    semantics validate the intermediate result after each op.
    """
    if not isinstance(ops, list) or not ops:
        raise CastPatchError("cast.yaml", "bad-op", "PATCH needs a non-empty ops list")
    working = copy.deepcopy(cast)
    if not isinstance(working, dict):
        raise CastPatchError("cast.yaml", "bad-op", "stored cast is not a mapping")
    for pos, raw in enumerate(ops):
        if not isinstance(raw, dict) or not isinstance(raw.get("op"), str):
            raise CastPatchError(
                "cast.yaml", "bad-op", f"ops[{pos}]: each op needs an 'op' name (got {raw!r})"
            )
        handler = _OP_HANDLERS.get(raw["op"])
        if handler is None:
            raise CastPatchError(
                "cast.yaml",
                "bad-op",
                f"ops[{pos}]: unknown op {raw['op']!r} (expected one of {sorted(_OP_HANDLERS)})",
            )
        _require_mapping(raw, raw["op"])
        handler(working, raw)
    return working


def validate_ops_atomic(
    cast: dict[str, Any], ops: list[Any], *, source: str = "cast.yaml"
) -> tuple[dict[str, Any], list[dict[str, str]]]:
    """Apply ``ops`` atomically: all ops validate before anything is returned.

    Returns ``(new_cast, [])`` when every op applies AND the merged result
    passes :func:`validate_cast`; otherwise ``(old_cast, errors)`` with the
    CLI-verbatim shaped errors and no partial application (the caller writes
    nothing). Structural errors become a single ``bad-op`` shaped error.
    """
    try:
        staged = apply_ops(cast, ops)
    except CastPatchError as exc:
        return cast, [exc.shaped()]
    errors = shaped_validation_errors(staged, source=source)
    if errors:
        return cast, errors
    return staged, []


def _check_new_voice(workspace, op):
    from tts.voices import engine_voice_names
    from text.cast import (
        CHARACTER_PALETTE,
        DEFAULT_FEMALE_POOL,
        DEFAULT_MALE_POOL,
        DEFAULT_FEMALE_VOICE,
        DEFAULT_MALE_VOICE,
        NARRATOR_VOICE,
        PALETTE_NARRATOR_VOICE,
    )

    engine = op.get("engine", "kokoro")
    models = workspace / "models"
    voices = engine_voice_names(models if models.is_dir() else Path("models"), engine)
    if voices is None and engine == "kokoro":
        voices = [
            *CHARACTER_PALETTE,
            *DEFAULT_FEMALE_POOL,
            *DEFAULT_MALE_POOL,
            DEFAULT_FEMALE_VOICE,
            DEFAULT_MALE_VOICE,
            NARRATOR_VOICE,
            PALETTE_NARRATOR_VOICE,
        ]
    if op["voice"] not in (voices or []):
        raise CastPatchError(CAST_FILENAME, "bad-op", f"Unknown {engine} voice {op['voice']!r}")


def mutate_cast(
    workspace: Path,
    book_id: str,
    *,
    ops: list | None = None,
    replacement: dict | None = None,
    expected_mtime: float | None = None,
    expected_revision: str | None = None,
    work_dir: Path | None = None,
    dry_run: bool = False,
    impact: dict | None = None,
) -> tuple[CastState, CastState]:
    """Read, check and commit under one exclusive lock. Return before and after."""
    work = book_dir(workspace, book_id, work_dir)
    path = work / CAST_FILENAME
    if not path.is_file():
        raise FileNotFoundError("cast.yaml: cast-not-found: draft first")
    with acquire_work_lock(work, cmd=CAST_COMMAND):
        if any(
            job["reserved"] for job in job_snapshots(workspace).get(os.path.normcase(book_id), [])
        ):
            raise WorkLockError("cast.yaml: work-lock-held: desktop job reserved this book")
        before = cast_state(work)
        if expected_revision is not None and expected_mtime is None:
            if expected_revision != before.revision:
                raise CastConflictError(before.mtime, before.cast, expected_revision)
        elif type(expected_mtime) in (float, int) and expected_revision is None:
            if expected_mtime != before.mtime:
                raise CastConflictError(before.mtime, before.cast, expected_mtime)
        else:
            raise CastPatchError(CAST_FILENAME, "bad-op", "Supply one revision or expected_mtime")
        if replacement is not None and ops is not None:
            raise CastPatchError(CAST_FILENAME, "bad-op", "Choose replacement or ops")
        staged = replacement if replacement is not None else apply_ops(before.cast, ops)
        if replacement is None:
            for op in ops:
                if op["op"] == "add_character":
                    _check_new_voice(workspace, op)
        errors = shaped_validation_errors(staged)
        if errors:
            raise CastPatchError(**errors[0])
        anchors = {
            (item["chapter"], item["block"], item["quote"])
            for item in staged.get(OVERRIDES_KEY, [])
            if "chapter" in item
        }
        if anchors:
            if not (work / "script.json").is_file():
                raise CastPatchError(
                    CAST_FILENAME, "draft-missing", "Draft required for quote keys"
                )
            anchors.difference_update(q.key for q in iter_draft_quotes(read_script(work)))
            if anchors:
                raise CastPatchError(CAST_FILENAME, "bad-op", f"Unknown draft quote {min(anchors)}")
        raw = yaml.safe_dump(staged, sort_keys=True, allow_unicode=True).encode("utf-8")
        if impact is not None:
            from cast_review import cast_impact

            impact.update(cast_impact(before.cast, staged, read_script(work)))
        if dry_run:
            return before, CastState(staged, before.mtime, False, hashlib.sha256(raw).hexdigest())
        fd, name = tempfile.mkstemp(dir=work)
        tmp = Path(name)
        try:
            with os.fdopen(fd, "wb") as stream:
                stream.write(raw)
            if tmp.stat().st_mtime <= before.mtime:
                os.utime(tmp, (before.mtime + 0.001, before.mtime + 0.001))
            stamp = tmp.stat().st_mtime
            if stamp <= before.mtime:
                raise OSError("Cannot advance cast mtime")
            after = CastState(staged, stamp, False, hashlib.sha256(raw).hexdigest())
            os.replace(tmp, path)
            return before, after
        finally:
            tmp.unlink(missing_ok=True)
