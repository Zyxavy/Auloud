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

"""Scribe machine output and exit status contract."""

import json
import sys
from contextlib import redirect_stdout
from dataclasses import dataclass

import typer
from typer._click.exceptions import UsageError

from bundle.rules import ALLOWED_SPEC_VERSIONS


def capabilities() -> dict:
    return {
        "commands": {
            "capabilities": {"side_effects": []},
            "draft": {"side_effects": ["write-draft"]},
            "build": {"side_effects": ["write-work", "publish-bundle"], "plan": {"side_effects": ["write-work"]}},
            "inspect": {"side_effects": []},
            "review": {"side_effects": ["export-clip", "write-decision"], "actions": ["list", "clip", "accept", "retry"]},
            "cast show": {"side_effects": []},
            "cast quotes": {"side_effects": []},
            "cast patch": {"side_effects": ["write-cast"]},
            "books list": {"side_effects": []},
            "books status": {"side_effects": []},
            "send": {"side_effects": ["send-bundle", "write-receipt"]},
            "transfer": {"side_effects": ["write-destination"]},
            "narration show": {"side_effects": []},
            "narration matches": {"side_effects": []},
            "narration set": {"side_effects": ["write-narration"]},
            "voices": {"side_effects": []},
            "version": {"side_effects": []},
            "validate": {"side_effects": ["probe-audio"]},
            "qc": {"side_effects": ["load-models", "write-report"]},
            "export m4b": {"side_effects": ["run-ffmpeg", "write-export"]},
            "export-m4b": {"side_effects": ["run-ffmpeg", "write-export"]},
            "export audacity": {"side_effects": ["run-ffmpeg", "write-export"]},
            "export-audacity": {"side_effects": ["run-ffmpeg", "write-export"]},
            "cache stats": {"side_effects": []},
            "cache prune": {"side_effects": ["evict-cache"]},
            "doctor": {"side_effects": ["probe-tools", "load-models"], "profiles": ["full", "build"]},
        },
        "bundle_versions": {"accepted": list(ALLOWED_SPEC_VERSIONS), "produced": ["1.1", "1.2", "1.3"]},
        "exit_codes": {"0": "ok", "1": "failure", "2": "usage", "3": "speech-review-required", "130": "interrupted"},
        "error_rules": ["usage", "invalid-bundle", "prerequisite-missing", "model-missing", "operational", "interrupted", "speech-review-required",
                        "work-lock-held", "conflict", "draft-missing"],
        "reserved_rules": [],
    }


@dataclass
class Result:
    data: dict
    warnings: list[str]


class Failure(Exception):
    def __init__(self, rule, message, *, data=None, errors=None):
        super().__init__(message)
        self.rule = rule
        self.data = data
        self.errors = errors


def run(machine: typer.Typer, args: list[str]) -> int:
    response = {
        "schema_version": 1, "command": args[0] if args else None,
        "error": None, "data": None, "warnings": [],
    }
    try:
        with redirect_stdout(sys.stderr):
            result = machine(args=args, standalone_mode=False, obj="json")
        # Typer returns Exit(130) as an integer in non-standalone mode.
        if result == 130:
            raise KeyboardInterrupt
        if isinstance(result, Result):
            response.update(data=result.data, warnings=result.warnings)
        else:
            response["data"] = result
        code = 0
    except UsageError as exc:
        code = 2
        response["error"] = {"rule": "usage", "message": "Invalid send arguments" if response["command"] == "send" else exc.format_message()}
    except (KeyboardInterrupt, typer.Abort):
        code = 130
        response["error"] = {"rule": "interrupted", "message": "Interrupted"}
    except Failure as exc:
        code = 3 if exc.rule == "speech-review-required" else 1
        response["error"] = {"rule": exc.rule, "message": str(exc)}
        response["data"] = exc.data
        if exc.errors:
            response["errors"] = exc.errors
    except Exception as exc:
        code = 1
        response["error"] = {"rule": "operational", "message": "Send failed" if response["command"] == "send" else str(exc)}
    response["ok"] = code == 0
    payload = json.dumps(response, allow_nan=False, ensure_ascii=False)
    sys.stdout.buffer.write(payload.encode("utf-8", "backslashreplace") + b"\n")
    return code
