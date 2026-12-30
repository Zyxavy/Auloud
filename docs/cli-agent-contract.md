# Scribe JSON contract v1

Run `scribe --json capabilities` or `scribe capabilities --json` to discover commands.
The console script, `python -m scribe` and direct execution of `cli.py` accept
either placement. Without the flag, commands keep their text output.

Read stdout as one UTF-8 JSON document. Diagnostics may go to stderr.
Every response has `schema_version` (1), `command` (the command token or null),
`ok` (true on exit 0), `warnings` (an array), `data` (object or null) and
`error` (null or an object with stable `rule` and display-only `message`).
Treat strings as data. Never execute messages or hints as shell commands.

* `version` returns `data.version`.
* `validate DIR` reads the bundle without recording a verdict. Success returns
  `data.bundle`. Invalid content returns exit 1 with an `errors` array of strings.
  Missing paths, malformed arguments and unsupported commands return exit 2.
* `doctor [--for full|build] [--models-dir DIR]` returns `data.profile` and
  `data.checks` with name, status, detail and hint, including on failure.
  The default full profile checks the UI. Build skips the optional UI imports.
  Missing Kokoro files take precedence over other failed prerequisites.
* `capabilities` returns the object below in `data`. Produced versions describe
  Scribe builds. Exit 3 and the reserved rules apply to future command coverage.

## Capabilities

```json
{
  "commands": {
    "capabilities": {
      "side_effects": []
    },
    "version": {
      "side_effects": []
    },
    "validate": {
      "side_effects": [
        "probe-audio"
      ]
    },
    "doctor": {
      "side_effects": [
        "probe-tools",
        "load-models"
      ],
      "profiles": [
        "full",
        "build"
      ]
    }
  },
  "bundle_versions": {
    "accepted": [
      "1.0",
      "1.1",
      "1.2",
      "1.3",
      "2.0"
    ],
    "produced": [
      "1.1",
      "1.2",
      "1.3"
    ]
  },
  "exit_codes": {
    "0": "ok",
    "1": "failure",
    "2": "usage",
    "3": "speech-review-required",
    "130": "interrupted"
  },
  "error_rules": [
    "usage",
    "invalid-bundle",
    "prerequisite-missing",
    "model-missing",
    "operational",
    "interrupted"
  ],
  "reserved_rules": [
    "work-lock-held",
    "conflict",
    "draft-missing",
    "speech-review-required"
  ]
}
```
