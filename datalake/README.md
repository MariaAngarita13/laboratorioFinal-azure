# Datalake de peticiones · Proyecto final (Sistemas Distribuidos, UPTC)

Cada módulo (gateway, auth, estudiantes, materias, inscripciones) escribe **una línea JSON por petición**.
El recolector la convierte en **Parquet** particionado por `year=/month=/day=/service=`, limpiando datos sensibles.

```
módulos ──► datalake/raw/*.jsonl      (temporal: cuerpos sin limpiar; NUNCA se sube ni se versiona)
              │ collector.py          valida, pseudonimiza, aplica redaction_policy.json
              ▼
            datalake/lake/year=2026/month=11/day=29/service=gateway/part-*.parquet
              │ compact.py (une archivos pequeños) · upload.py
              ▼
            bucket "logs-datalake" (privado)  ──►  queries.py / analítica
```

## Cómo llegan las líneas al recolector (justificación en una línea)
Despliegue local con Docker Compose: cada módulo escribe su JSONL en el volumen `./datalake/raw`
(`LOG_RAW_DIR=/app/raw-logs`) y el recolector lo lee de ahí. Además cada módulo imprime la misma línea por la
salida estándar, que es lo que recoge el servicio de logs de Azure en la nube (`LOG_STDOUT=false` lo apaga).

## trace_id
El Gateway crea el `trace_id` y lo reenvía en el encabezado `x-trace-id` a cada módulo; Inscripciones también lo
reenvía cuando consulta a Estudiantes y Materias. Cada módulo registra su propia línea con el mismo `trace_id`.

## Uso con datos reales (sistema corriendo)
```
pip install -r datalake/requirements.txt
python datalake/collector.py --root datalake --min-age-minutes 2     # JSONL -> Parquet limpio (borra el RAW)
python datalake/compact.py   --root datalake                          # una vez al día
python datalake/report.py    --root datalake
python datalake/queries.py   --root datalake --only q9                # privacidad: debe dar 0
python datalake/queries.py   --root datalake --find-traces            # trace_id que pasaron por varios módulos
python datalake/queries.py   --root datalake --trace <ID>
python datalake/upload.py    --root datalake --cloud azure --bucket logs-datalake --prune
```
`--keep-processed` solo sirve para practicar con datos sintéticos.

## Práctica sin nube
```
python datalake/generate_requests.py --root datalake_practica --start 2026-11-16 --days 3 --seed 7
python datalake/collector.py --root datalake_practica --chunk-rows 300 --keep-processed
python datalake/report.py --root datalake_practica
python datalake/compact.py --root datalake_practica --today 2026-11-19
python datalake/report.py --root datalake_practica
python datalake/queries.py --root datalake_practica
```

## Qué se guarda del cuerpo
Ver `redaction_policy.json`: solo los campos permitidos por endpoint; nunca contraseñas, tokens, correos, documentos
ni teléfonos; `user_id` se guarda como hash con sal (`LOG_SALT`); los archivos (fotos, PDF) no se guardan; el cuerpo de
`/api/auth/*` ni siquiera se registra en el middleware.

## Simulación de un semestre (paso 7)
Seis meses para ~3000 estudiantes, con calendario académico, picos de inscripción y efecto de la carga
(supuestos en `SUPUESTOS_SIMULACION.md`). Va a su propia carpeta y entra por el mismo camino que los datos reales:
```
python datalake/generate_semestre.py --root datalake_sim --start 2026-02-01 --days 181 --students 3000 --seed 42
python datalake/collector.py --root datalake_sim --chunk-rows 50000
python datalake/report.py    --root datalake_sim            # anote archivos y tamaño ANTES de compactar
python datalake/compact.py   --root datalake_sim --today 2026-08-02
python datalake/report.py    --root datalake_sim            # y DESPUÉS
python datalake/upload.py    --root datalake_sim --cloud azure --bucket logs-datalake --prefix simulado --prune
```
Necesita ~500 MB libres mientras corre (el RAW se borra al procesarlo). Resultado esperado con la semilla 42:
≈1,09 millones de filas, ≈29–31 MB en Parquet. Los datos simulados NO se mezclan con los reales
(carpeta `datalake_sim/`, prefijo `simulado` en el bucket) y la regla de retención de 30 días solo aplica a los reales.

Las horas están en **UTC** (Colombia es UTC-5).
