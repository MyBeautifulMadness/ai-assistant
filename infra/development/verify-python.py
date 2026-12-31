"""Run project unittest suites in the offline development container."""
import sys
import unittest
from pathlib import Path


def main():
    root = Path.cwd()
    # Discover subdirectories without requiring Python package markers in Godot test folders.
    directories = sorted({file.parent for file in Path("tests").rglob("test*.py")})
    if not directories:
        print("none")
        return
    sys.path.append(str(root))
    count = 0
    for directory in directories:
        # Discovery already recurses into packages.
        if (directory / "__init__.py").is_file() and any(
                parent in directories and all((p / "__init__.py").is_file()
                for p in (directory, *directory.parents) if parent in p.parents)
                for parent in directory.parents):
            continue
        loader = unittest.TestLoader()
        suite = loader.discover(str(directory), pattern="test*.py")
        result = unittest.TextTestRunner(verbosity=1, failfast=True).run(suite)
        if not result.wasSuccessful():
            raise SystemExit(1)
        count += result.testsRun - len(result.skipped)
    if not count:
        raise SystemExit("unittest: no executed tests in tests/**/test*.py")
    print("python")


if __name__ == "__main__":
    main()
