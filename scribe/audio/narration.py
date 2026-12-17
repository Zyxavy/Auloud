"""Book-local spoken forms and assembly pauses. The source script stays intact."""

import hashlib
import json
import re
from dataclasses import dataclass, field
from pathlib import Path


@dataclass(frozen=True)
class Pauses:
    sentence: int
    paragraph: int
    heading: int
    scene: int
    turn: int
    interruption: int
    tag: int


PROFILES = {
    "natural": Pauses(220, 450, 750, 1000, 320, 90, 100),
    "dramatic": Pauses(350, 650, 1100, 1500, 530, 140, 150),
    "fast": Pauses(150, 290, 500, 650, 210, 60, 70),
}


@dataclass(frozen=True)
class Narration:
    profile: str = "default"
    rules: tuple[tuple[str, str], ...] = ()
    pattern: re.Pattern | None = field(default=None, repr=False, compare=False)
    indices: tuple[int, ...] = ()

    @classmethod
    def parse(cls, data):
        if not isinstance(data, dict):
            raise ValueError("Expected book narration settings")
        profile = data.get("profile", "default")
        if not isinstance(profile, str) or profile not in ("default", *PROFILES):
            raise ValueError("Unknown pacing profile")
        rows = data.get("rules", [])
        if not isinstance(rows, list) or len(rows) > 256:
            raise ValueError("Use at most 256 pronunciation rules")
        seen = set()
        rules = []
        for row in rows:
            if not isinstance(row, dict):
                raise ValueError("Each rule needs a name and a spoken form")
            pair = []
            for key in ("match", "say"):
                value = row.get(key)
                if not isinstance(value, str):
                    raise ValueError("Use plain text for names and spoken forms")
                value = value.strip()
                if not 1 <= len(value) <= 120 or not any(c.isalpha() for c in value):
                    raise ValueError("Use 1 to 120 characters including a letter")
                if not all(c.isalnum() or c in " .'-\u2019" for c in value):
                    raise ValueError("Use plain spelling, spaces, apostrophes, periods or hyphens")
                pair.append(value)
            name, say = pair
            if name.casefold() in seen:
                raise ValueError(f"Duplicate pronunciation for {name}")
            seen.add(name.casefold())
            rules.append((name, say))
        indices = tuple(sorted(range(len(rules)), key=lambda i: -len(rules[i][0])))
        choices = "|".join(f"({re.escape(rules[i][0])})" for i in indices)
        pattern = re.compile(r"(?<!\w)(?:" + choices + r")(?!\w)", re.I) if choices else None
        return cls(profile, tuple(rules), pattern, indices)

    @classmethod
    def load(cls, work: Path):
        try:
            return cls.parse(json.loads((work / "narration.json").read_bytes()))
        except FileNotFoundError:
            return cls()

    def payload(self):
        return dict(profile=self.profile, rules=[dict(match=k, say=v) for k, v in self.rules])

    def revision(self):
        return hashlib.sha256(json.dumps(self.payload()).encode()).hexdigest()

    def spoken(self, text: str, counts: list[int] | None = None) -> str:
        if not self.pattern:
            return text

        def replace(match):
            index = self.indices[match.lastindex - 1]
            if counts is not None:
                counts[index] += 1
            return self.rules[index][1]

        return self.pattern.sub(replace, text)
