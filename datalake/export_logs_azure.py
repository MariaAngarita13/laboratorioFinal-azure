#!/usr/bin/env python3
"""
Exporta a <root>/raw/*.jsonl las líneas de log que los módulos imprimen por la salida estándar en Azure
(Container Apps -> Log Analytics), con el mismo nombre de archivo que usan en local, para pasarlas por collector.py.
Se ejecuta en Azure Cloud Shell (ya trae `az`). Guarda hasta dónde exportó en <root>/export_state.json
para no duplicar líneas si se vuelve a correr (los logs tardan unos minutos en aparecer en Log Analytics).

  python datalake/export_logs_azure.py --root datalake --hours 24
"""
import argparse, json, subprocess, sys
from datetime import datetime, timezone
from pathlib import Path

ap = argparse.ArgumentParser()
ap.add_argument("--root", default="datalake")
ap.add_argument("--resource-group", default="rg-distribuidos-lab4-prod")
ap.add_argument("--env", default="cae-distribuidos-lab4")
ap.add_argument("--hours", type=int, default=24, help="ventana inicial si todavía no hay export_state.json")
a = ap.parse_args()
root = Path(a.root); raw = root / "raw"; raw.mkdir(parents=True, exist_ok=True)
state_f = root / "export_state.json"


def az(*args):
    r = subprocess.run(["az", *args, "-o", "json", "--only-show-errors"], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return json.loads(r.stdout or "null")


ws = subprocess.run(["az", "containerapp", "env", "show", "-n", a.env, "-g", a.resource_group, "--query",
                     "properties.appLogsConfiguration.logAnalyticsConfiguration.customerId", "-o", "tsv"],
                    capture_output=True, text=True).stdout.strip()
if not ws:
    sys.exit("No se encontró el workspace de Log Analytics del entorno " + a.env)
since = json.loads(state_f.read_text())["last"] if state_f.exists() else None
cond = f"TimeGenerated > datetime({since})" if since else f"TimeGenerated > ago({a.hours}h)"

rows = []
for table, col in (("ContainerAppConsoleLogs_CL", "Log_s"), ("ContainerAppConsoleLogs", "Log")):
    q = (f"{table} | where {cond} | where {col} startswith '{{\"ts\"' | project TimeGenerated, line={col} | order by TimeGenerated asc | take 500000")
    try:
        rows = az("monitor", "log-analytics", "query", "-w", ws, "--analytics-query", q) or []
    except RuntimeError as e:
        print(f"(tabla {table}: {e.args[0][:120]})")
        continue
    if rows:
        break

handles, n, last = {}, 0, since
for r in rows:
    try:
        rec = json.loads(r["line"])
        ts = datetime.strptime(rec["ts"], "%Y-%m-%dT%H:%M:%S.%fZ")
    except (ValueError, KeyError, TypeError):
        continue
    key = f'{rec.get("service", "x")}-{rec.get("instance", "x")}-{ts:%Y%m%d-%H}.jsonl'
    if key not in handles:
        handles[key] = open(raw / key, "a", encoding="utf-8")
    handles[key].write(r["line"] + "\n")
    n += 1
    last = r["TimeGenerated"]
for h in handles.values():
    h.close()
if last:
    state_f.write_text(json.dumps({"last": last, "actualizado": datetime.now(timezone.utc).isoformat()}))
print(f"{n} líneas exportadas a {raw} ({len(handles)} archivos). Siguiente: python datalake/collector.py --root {a.root} --min-age-minutes 2")
