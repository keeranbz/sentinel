import os
from pathlib import Path
import subprocess
import sys


def main():
    root = Path(__file__).resolve().parent.parent
    wrapper = root / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    commands = (
        [str(wrapper), "test"],
        [sys.executable, "-B", "-m", "unittest", "discover", "-s", "scripts"],
    )
    for command in commands:
        result = subprocess.run(command, cwd=root)
        if result.returncode:
            return result.returncode
    return 0


if __name__ == "__main__":
    sys.exit(main())
