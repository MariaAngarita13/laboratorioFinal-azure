#!/usr/bin/env python3
"""
Retención local: borra carpetas year/month/day más viejas que N días. Por defecto SOLO SIMULA (--apply borra).
En el bucket la retención real se configura con una regla de ciclo de vida de su nube (ver la guía).
"""
import argparse, shutil
from datetime import datetime, timedelta, timezone
from pathlib import Path


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default="datalake")
    ap.add_argument("--days", type=int, default=30)
    ap.add_argument("--today", default=datetime.now(timezone.utc).strftime("%Y-%m-%d"))
    ap.add_argument("--apply", action="store_true")
    a = ap.parse_args()
    limit = datetime.strptime(a.today, "%Y-%m-%d") - timedelta(days=a.days)
    n = 0
    for d in sorted((Path(a.root) / "lake").glob("year=*/month=*/day=*")):
        y, m, dd = (x.split("=")[1] for x in d.relative_to(Path(a.root) / "lake").parts)
        if datetime(int(y), int(m), int(dd)) < limit:
            n += 1
            print(("BORRA " if a.apply else "borraría ") + str(d))
            if a.apply:
                shutil.rmtree(d)
    print(f"{n} carpetas fuera de retención (antes de {limit:%Y-%m-%d}).")
    if not a.apply:
        print("Simulación: use --apply para borrar de verdad.")


if __name__ == "__main__":
    main()
