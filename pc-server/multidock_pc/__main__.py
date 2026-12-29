"""Allow running with `python -m multidock_pc` and as a PyInstaller frozen entrypoint."""

from multidock_pc.main import cli_main

if __name__ == "__main__":
    cli_main()
