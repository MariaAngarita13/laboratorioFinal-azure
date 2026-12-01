# Supuestos de la simulación del semestre

Datos **simulados** (sintéticos). Ningún usuario, id ni cifra es real. Generados con
`python generate_semestre.py --root datalake_sim --start 2026-02-01 --days 181 --students 3000 --seed 42`
(misma semilla = mismos datos). Las horas de los registros están en UTC (Colombia es UTC-5).

## 1. Población y volumen
| Supuesto | Valor | Por qué |
|---|---|---|
| Estudiantes | 3000 (`sim-est-0001`…) | Tamaño pedido por la guía |
| Docentes / administradores | 150 / 8 (`sim-doc-…`, `sim-adm-…`) | Docentes cargan cursos y notas; pocos admins |
| Actividad por estudiante | lognormal(σ=0,6): unos pocos entran mucho más que el resto | Evita un tráfico "parejo" artificial |
| Cursos | 300, cupo 35–75 (≈16 500 cupos para ≈15 000 de demanda) | La demanda total (3000 × 4–6 cursos) casi llena la oferta |
| Popularidad de cursos | tipo Zipf (exponente 0,45) | Pocos cursos concentran la demanda y se llenan primero |
| Periodo | 181 días: 1 feb – 31 jul 2026 | Seis meses consecutivos |
| Volumen resultante | ≈1,09 millones de líneas, ≈29 MB en Parquet compactado | Medido en la corrida con semilla 42 |

## 2. Calendario académico (cada época cambia la tasa y la mezcla de peticiones)
| Época | Fechas | Sesiones por estudiante por semana | Qué pasa |
|---|---|---|---|
| preparacion | 01 feb – 08 feb | 0.15 | Preparación: docentes y administración cargan cursos; casi sin estudiantes |
| inscripcion | 09 feb – 15 feb | 1.2 | Semana de inscripción (la ventana lun–vie genera sus propias sesiones, ver sección 3) |
| adicion_cancel | 16 feb – 01 mar | 1.6 | Adición y cancelación: ajustes de horario, inscripciones y cancelaciones |
| clases_1 | 02 mar – 29 mar | 1.0 | Clases normales |
| parciales_1 | 30 mar – 12 abr | 2.2 | Parciales primer corte: consultas de detalle, notas y PDF |
| clases_2 | 13 abr – 10 may | 1.0 | Clases normales |
| parciales_2 | 11 may – 24 may | 2.0 | Parciales segundo corte |
| clases_3 | 25 may – 14 jun | 0.9 | Clases normales |
| finales | 15 jun – 05 jul | 2.6 | Exámenes finales y cierre de notas por docentes |
| notas | 06 jul – 12 jul | 3.0 | Consulta masiva de notas finales |
| cierre | 13 jul – 31 jul | 0.3 | Cierre / vacaciones: tráfico bajo |

## 3. Ventana de inscripción (el pico que se debe detectar)
- Ventana: lunes 9 a viernes 13 de febrero; abre 08:00 COT (13:00 UTC) y cierra 17:00 COT (22:00 UTC).
- Cada estudiante tiene asignado un día de inscripción: 50 % el primer día, 11 %, 7 % y 7 % los intermedios y **25 % el último día**.
- Primer día: la hora de llegada decae exponencialmente tras la apertura (media 70 min) → la mayor parte entra en las primeras horas.
- Último día: llegada antes del cierre, exponencial hacia atrás (media 90 min) → **repunte** antes de las 17:00.
- Cada estudiante intenta inscribir entre 4 y 6 cursos (hasta 3 intentos extra si alguno está lleno).
- El cupo se descuenta de verdad: cuando un curso se llena, el intento recibe **409 CupoAgotado**.
- Reintentos con la misma `Idempotency-Key` (doble clic / red): 2 % + 6 % × carga → `IdempotentReplay`.
- 0,4 % de intentos con estudiante o curso inexistente → 422. En horas pico algunos fallan con 503.

## 4. Mezcla de peticiones (peso de la siguiente acción dentro de una sesión)
Toda sesión empieza con un login (4 % falla con 401) y tiene 1 + geométrica(0,35) acciones (≈ 2,9 en promedio).
| Mezcla | Pesos |
|---|---|
| navegar | listar 38 · curso 30 · detalle 14 · pdf 6 · foto 8 · notas 4 |
| adicion | listar 22 · curso 20 · detalle 12 · pdf 4 · foto 2 · notas 2 · inscribir 22 · cancelar 16 |
| clases | listar 30 · curso 18 · detalle 24 · pdf 9 · foto 1 · notas 18 |
| parciales | listar 12 · curso 8 · detalle 30 · pdf 20 · foto 1 · notas 29 |
| notas | listar 4 · curso 2 · detalle 24 · pdf 4 · notas 66 |
| cierre | listar 20 · curso 15 · detalle 30 · pdf 12 · foto 3 · notas 20 |

Acciones y rutas: `listar` = GET /api/subjects (con caché HIT/MISS), `curso` = GET /api/courses/{id},
`detalle` = GET /api/students/{id}/detalle (recorre Estudiantes, Inscripciones y Materias), `pdf` = GET /api/subjects/{id}/pdf-url,
`foto` = POST /api/students/{id}/photo (multipart), `notas` = GET /api/grades, `inscribir` = POST /api/enrollments,
`cancelar` = PUT /api/enrollments/{id} (CANCELLED). Personal: POST/PUT /api/courses y PUT /api/grades/{id}.

## 5. Patrones por hora y por día de la semana
- Horas (hora COT): pico a media mañana (09–12), a media tarde (15–17) y una meseta nocturna (20–21); mínimo de madrugada.
- Día de la semana (lunes=1): 1,00 · 1,05 · 1,00 · 0,95 · 0,80 · 0,45 (sáb) · 0,35 (dom).

## 6. Efecto de la carga (picos)
- Capacidad nominal supuesta: **150 peticiones/min** con una réplica por módulo.
- Estrés `s = min(1, peticiones_por_minuto / 300)`.
- Latencia = mediana del módulo × (1 + 6·s²), con más dispersión al subir `s`.
- Probabilidad de 503 al inscribir = 0,05 % + 6 % · s³. Un 503 tarda 2–4,3 s (timeout 2 s + 1 reintento).
- Caché del catálogo: acierto = 55 % + 40 % · min(1, rpm/150) (con más tráfico, más probabilidad de que otro ya lo haya cargado).
- Incidente puntual: el 17 de abril (día 75), de 14:00 a 14:25 COT, Materias no responde (503 en los fallos de caché del catálogo y en el detalle de cursos).

## 7. Qué NO modela
Usuarios reales, fallos de red del cliente, picos por campañas externas, ni la lentitud del arranque en frío.
El formato de las líneas es el mismo que emiten los módulos reales y entran por `collector.py`.
