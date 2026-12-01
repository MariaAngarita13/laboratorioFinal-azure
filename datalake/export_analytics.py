#!/usr/bin/env python3
"""
Paso 8: consulta el datalake SIMULADO con DuckDB, exporta los agregados a CSV/JSON y arma el dashboard
(analitica/dashboard.html) con esos agregados incluidos, para que funcione en la sustentación sin el datalake.

  python datalake/export_analytics.py --root datalake_sim
"""
import argparse, json
from datetime import datetime, timezone
from pathlib import Path

import duckdb
from datetime import timedelta
from generate_semestre import EPOCHS

ap = argparse.ArgumentParser()
ap.add_argument("--root", default="datalake_sim")
ap.add_argument("--out", default="analitica")
ap.add_argument("--peak-rpm", type=int, default=100, help="un minuto es 'pico' si el Gateway recibe >= N peticiones")
a = ap.parse_args()
root, out = Path(a.root), Path(a.out)
(out / "agregados").mkdir(parents=True, exist_ok=True)
con = duckdb.connect()
con.execute("SET TimeZone='UTC'")
glob = (root / "lake" / "year=*" / "month=*" / "day=*" / "service=*" / "*.parquet").as_posix()
con.execute(f"CREATE VIEW l AS SELECT * FROM read_parquet('{glob}', hive_partitioning=true, hive_types_autocast=false)")
con.execute("CREATE VIEW gw AS SELECT * FROM l WHERE service='gateway'")
con.execute("CREATE TABLE gm AS SELECT date_trunc('minute', ts) AS m, count(*) AS rpm FROM gw GROUP BY 1")


def q(name, sql):
    df = con.execute(sql).df()
    for c in df.columns:
        if str(df[c].dtype).startswith("datetime"):
            df[c] = df[c].dt.strftime("%Y-%m-%d" if c == "fecha" else "%Y-%m-%dT%H:%M:%SZ")
    df.to_csv(out / "agregados" / f"{name}.csv", index=False)
    return json.loads(df.to_json(orient="records"))


lo, hi, rows = con.execute("SELECT min(ts), max(ts), count(*) FROM l").fetchone()
days = max(1, (hi.date() - lo.date()).days + 1)
sim = json.load(open(root / "simulacion_resumen.json", encoding="utf-8")) if (root / "simulacion_resumen.json").exists() else {}
P = a.peak_rpm
data = {
    "meta": {"fuente": f"{root.as_posix()}/lake (Parquet, DuckDB)", "desde": lo.strftime("%Y-%m-%d"), "hasta": hi.strftime("%Y-%m-%d"),
             "filas": rows, "dias": days, "generado": datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M UTC"),
             "umbral_pico_rpm": P, "capacidad_rpm": sim.get("parametros", {}).get("capacidad_nominal_rpm", 150),
             "estudiantes": sim.get("parametros", {}).get("students", 3000)},
    "trafico": q("trafico_diario", "SELECT cast(ts AS DATE) AS fecha, service, count(*) AS peticiones FROM l GROUP BY ALL ORDER BY 1, 2"),
    "picos": q("minutos_pico", "SELECT m AS minuto, rpm FROM gm ORDER BY rpm DESC LIMIT 8"),
    "ritmo": q("ritmo_gateway", f"SELECT (SELECT sum(rpm) FROM gm) / ({days} * 1440.0) AS promedio_semestre_rpm, avg(rpm) AS promedio_minutos_activos_rpm, "
                                f"count(*) FILTER (rpm >= {P}) AS minutos_pico, count(*) AS minutos_activos FROM gm")[0],
    "apertura": q("apertura_por_hora", "SELECT hour(ts) AS hora_utc, count(*) AS intentos FROM gw WHERE method='POST' AND route='/api/enrollments' "
                                       "AND cast(ts AS DATE) = (SELECT cast(m AS DATE) FROM gm ORDER BY rpm DESC LIMIT 1) GROUP BY 1 ORDER BY 1"),
    "inscripcion": q("inscripcion_por_dia", "SELECT cast(ts AS DATE) AS fecha, count(*) AS intentos, "
                                            "count(*) FILTER (status=201 AND coalesce(error_type,'')<>'IdempotentReplay') AS creadas, "
                                            "round(100.0*count(*) FILTER (status=409)/count(*), 1) AS pct_409 FROM gw "
                                            "WHERE method='POST' AND route='/api/enrollments' GROUP BY 1 ORDER BY intentos DESC LIMIT 6"),
    "mezcla": q("mezcla_peticiones", "SELECT service, method, route, count(*) AS n FROM l GROUP BY ALL ORDER BY n DESC"),
    "calidad": q("calidad_picos", f"""SELECT ambito, franja, count(*) AS n, round(quantile_cont(latency_ms, 0.5)) AS p50_ms,
        round(quantile_cont(latency_ms, 0.95)) AS p95_ms, round(100.0*count(*) FILTER (status=409)/count(*), 2) AS pct_409,
        round(100.0*count(*) FILTER (status>=500)/count(*), 2) AS pct_5xx FROM (
          SELECT 'todas las peticiones' AS ambito, CASE WHEN g.rpm >= {P} THEN 'pico' ELSE 'normal' END AS franja, w.latency_ms, w.status
          FROM gw w JOIN gm g ON date_trunc('minute', w.ts) = g.m
          UNION ALL
          SELECT 'POST /api/enrollments', CASE WHEN g.rpm >= {P} THEN 'pico' ELSE 'normal' END, w.latency_ms, w.status
          FROM gw w JOIN gm g ON date_trunc('minute', w.ts) = g.m WHERE w.method='POST' AND w.route='/api/enrollments')
        GROUP BY ALL ORDER BY 1, 2 DESC"""),
    "embudo": q("embudo", """SELECT
        count(DISTINCT user_hash) FILTER (route='/api/auth/login' AND status=200) AS login,
        count(DISTINCT user_hash) FILTER (route='/api/subjects' AND status=200) AS ve_materias,
        count(DISTINCT user_hash) FILTER (route='/api/students/{id}/detalle' AND status=200) AS ve_detalle,
        count(DISTINCT user_hash) FILTER (route='/api/enrollments' AND method='POST' AND status=201) AS inscribe
        FROM l WHERE service IN ('gateway','auth') AND role='ESTUDIANTE'""")[0],
    "calor": q("mapa_calor", "SELECT dayofweek(ts) AS dia, hour(ts) AS hora, count(*) AS peticiones FROM gw GROUP BY ALL ORDER BY 1, 2"),
    "mensual": q("resumen_mensual", f"""SELECT a.*, p.pico_rpm FROM (SELECT strftime(ts,'%Y-%m') AS mes, count(*) AS peticiones,
        count(DISTINCT user_hash) AS usuarios, round(quantile_cont(latency_ms,0.5)) AS p50_ms, round(quantile_cont(latency_ms,0.95)) AS p95_ms,
        round(100.0*count(*) FILTER (status>=500)/count(*),2) AS pct_5xx,
        count(*) FILTER (method='POST' AND route='/api/enrollments' AND status=201 AND coalesce(error_type,'')<>'IdempotentReplay') AS inscripciones
        FROM gw GROUP BY 1) a JOIN (SELECT strftime(m,'%Y-%m') AS mes, max(rpm) AS pico_rpm FROM gm GROUP BY 1) p USING (mes) ORDER BY mes"""),
    "categorias": q("mezcla_mensual", """SELECT strftime(ts,'%Y-%m') AS mes, CASE WHEN route='/api/auth/login' THEN 'Login'
        WHEN route='/api/subjects' THEN 'Catálogo' WHEN route LIKE '/api/subjects/{id}/pdf%' THEN 'PDF' WHEN route LIKE '/api/courses%' THEN 'Cursos'
        WHEN route='/api/students/{id}/detalle' THEN 'Detalle estudiante' WHEN route LIKE '/api/enrollments%' THEN 'Inscripciones'
        WHEN route LIKE '/api/grades%' THEN 'Notas' WHEN route LIKE '%/photo' THEN 'Foto' ELSE 'Otras' END AS categoria, count(*) AS n
        FROM gw GROUP BY ALL ORDER BY 1, 2"""),
    "semanal": q("trafico_semanal", "SELECT cast(date_trunc('week', ts) AS DATE) AS fecha, count(*) AS peticiones, count(DISTINCT user_hash) AS usuarios FROM gw GROUP BY 1 ORDER BY 1"),
    "ventana": q("inscripcion_diaria", """SELECT cast(ts AS DATE) AS fecha, count(*) AS intentos,
        count(*) FILTER (status=201 AND coalesce(error_type,'')<>'IdempotentReplay') AS creadas, count(*) FILTER (status=409) AS cupo_agotado,
        count(*) FILTER (status>=500) AS errores FROM gw WHERE method='POST' AND route='/api/enrollments' GROUP BY 1 HAVING count(*) >= 100 ORDER BY 1 LIMIT 14"""),
    "cache": q("cache_catalogo", "SELECT cache, count(*) AS n FROM gw WHERE cache IS NOT NULL GROUP BY 1"),
}
d0 = lo.date()
data["epocas"] = [{"nombre": n, "desde": (d0 + timedelta(days=x)).isoformat(), "hasta": (d0 + timedelta(days=min(y, days - 1))).isoformat()}
                  for n, x, y, _r, _m in EPOCHS if x < days]
(out / "agregados" / "agregados.json").write_text(json.dumps(data, ensure_ascii=False, indent=1), encoding="utf-8")
tpl = (Path(__file__).with_name("dashboard_template.html")).read_text(encoding="utf-8")
(out / "dashboard.html").write_text(tpl.replace("__DATA__", json.dumps(data, ensure_ascii=False)), encoding="utf-8")
print(f"{rows:,} filas ({data['meta']['desde']} a {data['meta']['hasta']}) -> {out}/agregados/*.csv, agregados.json y {out}/dashboard.html")
