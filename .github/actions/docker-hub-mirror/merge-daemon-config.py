"""Change only the runner's Docker Hub mirror list, never auth or TLS."""
import json
import sys

MIRROR = "https://mirror.gcr.io"


def has_mirror(items):
    return isinstance(items, list) and any(
        isinstance(item, str) and item.rstrip("/") == MIRROR for item in items
    )


def main():
    check_active = sys.argv[1:] == ["--check-active"]
    source = sys.stdin.read()
    try:
        config = json.loads(source)
        if check_active:
            return 0 if has_mirror(config) else 1
        if not isinstance(config, dict):
            raise ValueError()
        mirrors = config.get("registry-mirrors", [])
        if not isinstance(mirrors, list) or not all(isinstance(item, str) for item in mirrors):
            raise ValueError()
    except ValueError:
        if not check_active:
            print("Invalid Docker daemon JSON or registry-mirrors setting.", file=sys.stderr)
        return 1
    if has_mirror(mirrors):
        sys.stdout.write(source)
    else:
        print(json.dumps({**config, "registry-mirrors": [*mirrors, MIRROR]}, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
