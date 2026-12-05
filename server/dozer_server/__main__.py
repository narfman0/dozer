from __future__ import annotations

import argparse
import logging
from pathlib import Path

from aiohttp import web

from .app import create_app
from .config import load


def main() -> None:
    parser = argparse.ArgumentParser(prog="dozer-server")
    parser.add_argument("--config", type=Path, default=Path("server.toml"))
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    cfg = load(args.config)
    # handler_cancellation: a phone that drops the connection mid-reply cancels the handler, which stops Hermes.
    web.run_app(create_app(cfg), host=cfg.host, port=cfg.port, handler_cancellation=True)


if __name__ == "__main__":
    main()
