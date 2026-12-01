
#!/usr/bin/env python3
"""
Análisis de comportamiento y trazabilidad con DuckDB sobre el datalake.

  python queries.py
  python queries.py --only q4
  python queries.py --day 2026-11-18
  python queries.py --trace 3ba9f6c51f32d231
  python queries.py --find-traces
  python queries.py --glob "s3://MI-BUCKET/year=*/month=*/day=*/service=*/*.parquet"
"""

import argparse
import time
from pathlib import Path

import duckdb


def main():
    ap = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter
    )
    ap.add_argument("--root", default="datalake")
    ap.add_argument("--glob", help="Ruta/patrón de los Parquet")
    ap.add_argument("--only", help="Ejecutar una consulta específica")
    ap.add_argument("--day", help="YYYY-MM-DD")
    ap.add_argument("--trace")
    ap.add_argument(
        "--find-traces",
        action="store_true",
        help="Lista trace_id que pasaron por dos o más módulos"
    )

    a = ap.parse_args()

    con = duckdb.connect()
    con.execute("SET TimeZone='UTC'")

    g = a.glob or str(
        Path(a.root) / "lake" / "year=*" / "month=*" /
        "day=*" / "service=*" / "*.parquet"
    )

    if g.startswith(("s3://", "gs://", "az://", "abfss://")):
        con.execute("INSTALL httpfs; LOAD httpfs;")

    where = ""

    if a.day:
        y, m, d = a.day.split("-")
        where = (
            f"WHERE year={int(y)} "
            f"AND month={int(m)} "
            f"AND day={int(d)}"
        )

    src = (
        f"(SELECT * FROM read_parquet("
        f"'{g}', hive_partitioning=true, "
        f"hive_types_autocast=false, filename=true) {where})"
    )

    def run(title, sql):
        t = time.perf_counter()
        df = con.execute(sql).df()
        elapsed = (time.perf_counter() - t) * 1000

        print(f"\n== {title} ({elapsed:.0f} ms)")
        print(df.to_string(index=False) if len(df) else "(sin filas)")

    # Buscar trazas que recorrieron varios módulos
    if a.find_traces:
        run(
            "trace_id que recorrieron varios módulos",
            f"""
            SELECT
                trace_id,
                count(DISTINCT service) AS modulos,
                string_agg(DISTINCT service, ', ') AS servicios,
                min(method || ' ' || route) AS peticion
            FROM {src}
            GROUP BY trace_id
            HAVING count(DISTINCT service) >= 2
            ORDER BY modulos DESC, trace_id
            LIMIT 8
            """
        )
        con.close()
        return

    # Consultar una traza específica
    if a.trace:
        run(
            f"Traza {a.trace}",
            f"""
            SELECT
                ts, service, instance, method, route,
                status, latency_ms, error_type, request_body
            FROM {src}
            WHERE trace_id = '{a.trace}'
            ORDER BY ts, service
            """
        )
        con.close()
        return

    # Consultas analíticas
    Q = {
        "q1": (
            "Rutas más usadas en el Gateway",
            f"""
            SELECT
                method,
                route,
                count(*) AS peticiones,
                count(DISTINCT user_hash) AS usuarios
            FROM {src}
            WHERE service='gateway'
            GROUP BY ALL
            ORDER BY peticiones DESC
            LIMIT 8
            """
        ),

        "q2": (
            "Tráfico por hora del día (hora UTC)",
            f"""
            SELECT
                hour(ts) AS hora_utc,
                count(*) AS peticiones
            FROM {src}
            WHERE service='gateway'
            GROUP BY 1
            ORDER BY 1
            """
        ),

        "q3": (
            "Embudo: usuarios distintos que llegan a cada paso",
            f"""
            SELECT
                count(DISTINCT user_hash)
                    FILTER (
                        route IN ('/api/auth/login','/auth/login')
                        AND status=200
                    ) AS paso1_login_ok,

                count(DISTINCT user_hash)
                    FILTER (
                        route IN ('/api/subjects','/api/materias')
                        AND status=200
                    ) AS paso2_ve_materias,

                count(DISTINCT user_hash)
                    FILTER (
                        route IN (
                            '/api/students/{{id}}/detalle',
                            '/api/students/{{id}}/detail',
                            '/api/estudiantes/{{id}}/detalle'
                        )
                    ) AS paso3_ve_detalle,

                count(DISTINCT user_hash)
                    FILTER (
                        route IN (
                            '/api/enrollments',
                            '/api/inscripciones'
                        )
                        AND method='POST'
                        AND status=201
                    ) AS paso4_inscribe

            FROM {src}
            WHERE service IN ('gateway','auth')
            """
        ),

        "q4": (
            "Latencia p50 / p95 por ruta (sin errores 5xx)",
            f"""
            SELECT
                route,
                count(*) AS n,
                round(quantile_cont(latency_ms, 0.5)) AS p50_ms,
                round(quantile_cont(latency_ms, 0.95)) AS p95_ms
            FROM {src}
            WHERE service='gateway'
              AND status < 500
            GROUP BY route
            ORDER BY n DESC
            """
        ),

        "q5": (
            "Errores 5xx por día, hora y servicio",
            f"""
            SELECT
                year || '-' || month || '-' || day AS fecha,
                hour(ts) AS hora_utc,
                service,
                count(*) AS errores
            FROM {src}
            WHERE status >= 500
            GROUP BY ALL
            ORDER BY errores DESC
            LIMIT 6
            """
        ),

        "q6": (
            "Aciertos de caché en /api/subjects (catálogo)",
            f"""
            SELECT
                year || '-' || month || '-' || day AS fecha,
                count(*) FILTER (cache='HIT') AS hit,
                count(*) FILTER (cache='MISS') AS miss,
                round(
                    100.0 * count(*) FILTER (cache='HIT') /
                    count(*), 1
                ) AS hit_pct
            FROM {src}
            WHERE service='gateway'
              AND cache IS NOT NULL
            GROUP BY ALL
            ORDER BY 1
            """
        ),

        "q7": (
            "CONSISTENCIA: resultados de POST /api/enrollments por curso",
            f"""
            SELECT
                curso_id,
                count(*) AS intentos,

                count(*) FILTER (
                    status=201
                    AND coalesce(error_type,'') <> 'IdempotentReplay'
                ) AS creadas,

                count(*) FILTER (status=409) AS cupo_agotado,

                count(*) FILTER (
                    status IN (404,422)
                ) AS referencia_invalida,

                count(*) FILTER (status=503) AS modulo_caido,

                count(*) FILTER (
                    error_type='IdempotentReplay'
                ) AS reintentos_idempotentes

            FROM {src}
            WHERE service='inscripciones'
              AND method='POST'
              AND route IN ('/api/enrollments','/inscripciones')
            GROUP BY curso_id
            ORDER BY cupo_agotado DESC
            LIMIT 5
            """
        ),

        "q8": (
            "CONSISTENCIA: claves de idempotencia con más de una inscripción creada",
            f"""
            SELECT count(*) AS claves_duplicadas
            FROM (
                SELECT idempotency_key
                FROM {src}
                WHERE service='inscripciones'
                  AND status=201
                  AND idempotency_key IS NOT NULL
                  AND coalesce(error_type,'') <> 'IdempotentReplay'
                GROUP BY 1
                HAVING count(*) > 1
            )
            """
        ),

        "q9": (
            "Verificación de privacidad: cuerpos con contraseña, correo o token",
            f"""
            SELECT
                count(*) AS cuerpos_con_datos_sensibles
            FROM {src}
            WHERE request_body ILIKE '%password%'
               OR request_body ILIKE '%@%'
               OR request_body ILIKE '%eyJ%'
            """
        )
    }

    for k, (title, sql) in Q.items():
        if a.only and a.only.lower() != k:
            continue

        run(f"{k.upper()} · {title}", sql)

    # Prueba de lectura y poda de particiones
    if not a.only:
        print("\n== Poda de carpetas (partition pruning)")

        tot = con.execute(
            f"SELECT count(DISTINCT filename) FROM {src}"
        ).fetchone()[0]

        t = time.perf_counter()

        n_all = con.execute(
            f"SELECT count(*) FROM {src} WHERE status >= 500"
        ).fetchone()[0]

        t_all = (time.perf_counter() - t) * 1000

        full = (
            f"(SELECT * FROM read_parquet("
            f"'{g}', hive_partitioning=true, "
            f"hive_types_autocast=false, filename=true))"
        )

        # Partición de prueba conocida: 18 de noviembre, Gateway
        y, mo, d, svc = 2026, 11, 18, "gateway"

        t = time.perf_counter()

        resultado = con.execute(
            f"""
            SELECT
                count(*) AS registros,
                count(DISTINCT filename) AS archivos,
                count(*) FILTER (WHERE status >= 500) AS errores_5xx
            FROM {full}
            WHERE year={y}
              AND month={mo}
              AND day={d}
              AND service='{svc}'
            """
        ).fetchone()

        n1, f1, errores = resultado

        t1 = (time.perf_counter() - t) * 1000

        print(
            f"Todo el datalake        : "
            f"{n_all:>6,} errores 5xx | "
            f"{tot} archivos | {t_all:.0f} ms"
        )

        print(
            f"{y}-{mo:02d}-{d:02d} + {svc:<12}: "
            f"{errores:>6,} errores 5xx | "
            f"{n1:,} registros | {f1} archivos | {t1:.0f} ms"
        )

    con.close()


if __name__ == "__main__":
    main()
