#!/usr/bin/env python3
"""Gate entry point: verify the pinned PetClinic source (see petclinic-source.py)."""

from __future__ import annotations

import runpy
import sys
from pathlib import Path


def main(argv: list[str]) -> None:
    sys.argv = [str(Path(__file__).with_name("petclinic-source.py")), "check", *argv]
    runpy.run_path(str(Path(__file__).with_name("petclinic-source.py")), run_name="__main__")


if __name__ == "__main__":
    main(sys.argv[1:])
