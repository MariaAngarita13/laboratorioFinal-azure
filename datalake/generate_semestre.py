#!/usr/bin/env python3
"""
Simulador de un SEMESTRE COMPLETO (paso 7 de la guía): seis meses de peticiones hipotéticas para ~3000
estudiantes, con el mismo formato que emiten los módulos reales (una línea JSON por petición y por módulo
que participa, todas con el mismo trace_id). Escribe JSONL en <root>/raw; de ahí en adelante sigue el camino
normal: collector.py -> compact.py -> upload.py (NO se escribe directo en Parquet).

  python generate_semestre.py --root datalake_sim --start 2026-02-01 --days 181 --students 3000 --seed 42
  python collector.py --root datalake_sim --chunk-rows 50000
  python compact.py   --root datalake_sim --today 2026-08-01
  python upload.py    --root datalake_sim --cloud azure --bucket logs-datalake --prefix simulado --prune

Todo es sintético: ids como "sim-est-0001". Nunca datos reales. Con la misma --seed da exactamente lo mismo.
Los supuestos (calendario, mezcla de peticiones, picos, efecto de la carga) están en SUPUESTOS_SIMULACION.md
y se resumen en la salida. Las horas de los registros están en UTC (Colombia es UTC-5).
"""
import argparse, bisect, json, math, random, time, uuid
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from pathlib import Path

COT = timedelta(hours=5)  # UTC = hora de Colombia + 5

# ----------------------------------------------------------------------------------------------------------
# CALENDARIO ACADÉMICO (días contados desde --start, que se asume DOMINGO: semana 0 = preparación)
# Cada época tiene su propia tasa de sesiones por estudiante y por semana y su propia mezcla de acciones.
# ----------------------------------------------------------------------------------------------------------
EPOCHS = [  # (nombre, día_inicio, día_fin_incluido, sesiones/estudiante/semana, mezcla de acciones)
    ("preparacion",      0,   7, 0.15, "navegar"),
    ("inscripcion",      8,  14, 1.20, "navegar"),       # además de las sesiones de inscripción (ver abajo)
    ("adicion_cancel",  15,  28, 1.60, "adicion"),
    ("clases_1",        29,  56, 1.00, "clases"),
    ("parciales_1",     57,  70, 2.20, "parciales"),
    ("clases_2",        71,  98, 1.00, "clases"),
    ("parciales_2",     99, 112, 2.00, "parciales"),
    ("clases_3",       113, 133, 0.90, "clases"),
    ("finales",        134, 154, 2.60, "parciales"),
    ("notas",          155, 161, 3.00, "notas"),         # consulta masiva de notas finales
    ("cierre",         162, 999, 0.30, "cierre"),
]
WINDOW_FIRST_DAY, WINDOW_LAST_DAY = 8, 12                  # ventana de inscripción: lunes a viernes
WINDOW_OPEN_UTC_H, WINDOW_CLOSE_UTC_H = 13, 22              # abre 08:00 COT, cierra 17:00 COT
WINDOW_DAY_SHARE = [0.50, 0.11, 0.07, 0.07, 0.25]           # reparto de estudiantes por día de la ventana
INCIDENT_DAY, INCIDENT_START_COT, INCIDENT_MIN = 75, 14.0, 25   # Materias caído 25 min (hora 14:00 COT)

MIX = {  # pesos de la acción siguiente dentro de una sesión (después del login)
    "navegar":   {"listar": 38, "curso": 30, "detalle": 14, "pdf": 6, "foto": 8, "notas": 4},
    "adicion":   {"listar": 22, "curso": 20, "detalle": 12, "pdf": 4, "foto": 2, "notas": 2, "inscribir": 22, "cancelar": 16},
    "clases":    {"listar": 30, "curso": 18, "detalle": 24, "pdf": 9, "foto": 1, "notas": 18},
    "parciales": {"listar": 12, "curso": 8, "detalle": 30, "pdf": 20, "foto": 1, "notas": 29},
    "notas":     {"listar": 4, "curso": 2, "detalle": 24, "pdf": 4, "foto": 0, "notas": 66},
    "cierre":    {"listar": 20, "curso": 15, "detalle": 30, "pdf": 12, "foto": 3, "notas": 20},
}
HOUR_COT = [0.3, 0.2, 0.15, 0.1, 0.1, 0.3, 1, 2, 4, 6, 7, 7, 6, 5, 6, 7, 7, 6, 5, 5, 6, 5, 3, 1.5]
WEEKDAY = [1.0, 1.05, 1.0, 0.95, 0.8, 0.45, 0.35]           # lunes..domingo (el domingo 1 = día 0 es domingo)
WEEKDAY_MEAN = sum(WEEKDAY) / 7

CAP_RPM = 150          # capacidad nominal (1 réplica por módulo): peticiones/min que atiende sin degradarse
N_COURSES = 300
PERIOD = "2026-1"

# mediana de latencia (ms) del módulo, en condiciones normales
LAT = {"auth_login": 70, "est_get": 18, "mat_get": 22, "mat_list": 30, "ins_list": 28, "ins_post": 85,
       "ins_put": 40, "pdf": 160, "foto": 380, "notas": 35}


class Sim:
    def __init__(self, a):
        self.a = a
        self.r = random.Random(a.seed)
        self.n = a.students
        self.d0 = datetime.strptime(a.start, "%Y-%m-%d").replace(tzinfo=timezone.utc)
        # actividad heterogénea: algunos estudiantes entran mucho más que otros
        w = [self.r.lognormvariate(0, 0.6) for _ in range(self.n)]
        acc, self.cum = 0.0, []
        for x in w:
            acc += x
            self.cum.append(acc)
        self.total_w = acc
        self.teachers = max(20, self.n // 20)
        self.admins = 8
        # cursos: capacidad y popularidad (tipo Zipf: pocos cursos concentran la demanda)
        self.cap = {c: self.r.randint(35, 75) for c in range(1, N_COURSES + 1)}
        self.pop = [1 / (c ** 0.45) for c in range(1, N_COURSES + 1)]
        self.pop_cum = []
        acc = 0.0
        for p in self.pop:
            acc += p
            self.pop_cum.append(acc)
        self.seats = dict(self.cap)
        self.enr = defaultdict(list)       # estudiante -> [(enrollment_id, curso)]
        self.next_enr = 1
        self.window_day = [self._pick_window_day() for _ in range(self.n)]
        self.target = [self.r.randint(4, 6) for _ in range(self.n)]
        self.done = [0] * self.n
        self.cnt = Counter()               # conteo por tipo de acción
        self.status_cnt = Counter()
        self.lines = 0
        self.files = {}
        self.cache_hits = 0
        self.cache_total = 0

    # ------------------------------------------------------------------ utilidades
    def _pick_window_day(self):
        x, acc = self.r.random(), 0.0
        for i, s in enumerate(WINDOW_DAY_SHARE):
            acc += s
            if x < acc:
                return WINDOW_FIRST_DAY + i
        return WINDOW_LAST_DAY

    def student(self):
        return bisect.bisect_left(self.cum, self.r.random() * self.total_w)

    def course(self):
        return bisect.bisect_left(self.pop_cum, self.r.random() * self.pop_cum[-1]) + 1

    def uid(self, i):
        return f"sim-est-{i + 1:04d}"

    def epoch(self, day):
        for name, a, b, rate, mix in EPOCHS:
            if a <= day <= b:
                return name, rate, mix
        return EPOCHS[-1][0], EPOCHS[-1][3], EPOCHS[-1][4]

    def hour_cot(self):
        return self.r.choices(range(24), HOUR_COT)[0]

    def tid(self):
        return "%016x" % self.r.getrandbits(64)

    # ------------------------------------------------------------------ plan de eventos de un día
    def plan_day(self, day):
        """Devuelve la lista de eventos (t_ms, kind, uidx, datos) del día, sin ordenar."""
        a = self.a
        date = self.d0 + timedelta(days=day)
        wd = date.weekday()
        name, rate, mix = self.epoch(day)
        ev = []
        local_midnight_utc_ms = int((date + COT).timestamp() * 1000)   # 00:00 COT del día = 05:00 UTC

        # 1) sesiones normales de estudiantes
        lam = self.n * rate / 7 * WEEKDAY[wd] / WEEKDAY_MEAN
        sessions = max(0, int(self.r.gauss(lam, math.sqrt(max(lam, 1)))))
        if name == "notas" and wd >= 5:
            sessions = int(sessions * 0.6)
        for _ in range(sessions):
            i = self.student()
            t = local_midnight_utc_ms + (self.hour_cot() * 3600 + self.r.randint(0, 3599)) * 1000 + self.r.randint(0, 999)
            ev.append((t, "login", i, None))
            t += self.r.randint(1500, 6000)
            for _k in range(1 + self._geom(0.35)):
                act = self.r.choices(list(MIX[mix]), list(MIX[mix].values()))[0]
                ev.append((t, act, i, None))
                t += self.r.randint(2000, 40000)

        # 2) sesiones de inscripción: concentradas al abrir la ventana y el último día
        if WINDOW_FIRST_DAY <= day <= WINDOW_LAST_DAY:
            k = day - WINDOW_FIRST_DAY
            open_ms = int(date.timestamp() * 1000) + WINDOW_OPEN_UTC_H * 3600 * 1000
            close_ms = int(date.timestamp() * 1000) + WINDOW_CLOSE_UTC_H * 3600 * 1000
            for i in range(self.n):
                if self.window_day[i] != day:
                    continue
                if k == 0:                      # apertura: decae rápido (media 70 min)
                    t = open_ms + int(min(self.r.expovariate(1 / 70), 480) * 60000)
                elif k == WINDOW_LAST_DAY - WINDOW_FIRST_DAY:   # último día: repunte antes del cierre (media 90 min)
                    t = close_ms - int(min(self.r.expovariate(1 / 90), 480) * 60000)
                else:                           # días intermedios: reparto normal durante el horario
                    t = open_ms + int(self.r.random() * (close_ms - open_ms))
                ev.append((t, "login", i, None))
                t += self.r.randint(1500, 5000)
                ev.append((t, "listar", i, None))
                t += self.r.randint(3000, 15000)
                for _ in range(self.target[i] + 3):          # intentos planeados; se omiten si ya completó
                    ev.append((t, "inscribir", i, {"curso": self.course(), "ventana": True}))
                    t += self.r.randint(4000, 25000)

        # 3) personal (docentes y administradores)
        if name in ("preparacion", "inscripcion", "adicion_cancel"):
            for _ in range(self.r.randint(8, 30) if wd < 5 else self.r.randint(0, 5)):
                t = local_midnight_utc_ms + (self.hour_cot() * 3600 + self.r.randint(0, 3599)) * 1000
                ev.append((t, "staff_curso", -1 - self.r.randrange(self.admins + self.teachers), None))
        if name in ("parciales_1", "parciales_2", "finales", "notas"):
            for _ in range(self.r.randint(40, 120) if wd < 5 else self.r.randint(0, 15)):
                t = local_midnight_utc_ms + (self.hour_cot() * 3600 + self.r.randint(0, 3599)) * 1000
                ev.append((t, "staff_notas", -1 - self.r.randrange(self.teachers), None))
        return ev, name

    def _geom(self, p):
        n = 0
        while self.r.random() > p and n < 8:
            n += 1
        return n

    # ------------------------------------------------------------------ modelo de carga
    def stress(self, rpm):
        return min(1.0, rpm / (2 * CAP_RPM))

    def lat(self, median, s, sigma=0.35):
        m = median * (1 + 6 * s * s)
        return max(1, int(self.r.lognormvariate(math.log(m), sigma + 0.35 * s)))

    # ------------------------------------------------------------------ salida
    def emit(self, t_ms, service, inst, trace, method, path, status, latency, user, role,
             body=None, query=None, idem=None, err=None, resp=None):
        ts = datetime.fromtimestamp(t_ms / 1000, tz=timezone.utc)
        row = {"ts": ts.strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (t_ms % 1000), "service": service,
               "instance": inst, "trace_id": trace, "method": method, "path": path, "query": query,
               "status": status, "latency_ms": latency, "user_id": user, "role": role,
               "idempotency_key": idem, "error_type": err, "request_body": body}
        if resp is not None:
            row["response_body"] = resp
        key = (service, inst, ts.strftime("%Y%m%d-%H"))
        fh = self.files.get(key)
        if fh is None:
            fh = open(self.raw / f"{service}-{inst}-{key[2]}.jsonl", "a", encoding="utf-8")
            self.files[key] = fh
        fh.write(json.dumps(row, ensure_ascii=False) + "\n")
        self.lines += 1
        self.status_cnt[(service, status)] += 1

    def gw(self):
        return self.r.choice(["gw-1", "gw-2"])

    # ------------------------------------------------------------------ ejecución de un evento
    def run(self, t, kind, i, data, rpm, day_mat_down):
        r = self.r
        s = self.stress(rpm)
        tr = self.tid()
        staff = i < 0
        if staff:
            user, role = (f"sim-doc-{-i:03d}" if -i > self.admins else f"sim-adm-{-i:02d}"), \
                         ("DOCENTE" if -i > self.admins else "ADMIN")
        else:
            user, role = self.uid(i), "ESTUDIANTE"
        gw = self.gw()
        self.cnt[kind] += 1

        if kind == "login":
            ok = r.random() > 0.04
            la = self.lat(LAT["auth_login"], s)
            st = 200 if ok else 401
            err = None if ok else "CredencialesInvalidas"
            self.emit(t, "gateway", gw, tr, "POST", "/api/auth/login", st, la + r.randint(8, 18), None, None, err=err)
            self.emit(t + 5, "auth", "auth-1", tr, "POST", "/api/auth/login", st, la, user, role, err=err)
            return

        if kind == "listar":
            self.cache_total += 1
            hit = r.random() < (0.55 + 0.4 * min(1.0, rpm / CAP_RPM))
            mat_fail = day_mat_down and not hit
            if hit:
                self.cache_hits += 1
                self.emit(t, "gateway", gw, tr, "GET", "/api/subjects", 200, r.randint(2, 9), user, role, resp={"cache": "HIT"})
            elif mat_fail:
                self.emit(t, "gateway", gw, tr, "GET", "/api/subjects", 503, r.randint(2000, 4200), user, role,
                          err="ModuloNoDisponible", resp={"cache": "MISS"})
            else:
                la = self.lat(LAT["mat_list"], s)
                self.emit(t, "gateway", gw, tr, "GET", "/api/subjects", 200, la + r.randint(6, 14), user, role, resp={"cache": "MISS"})
                self.emit(t + 4, "materias", "mat-1", tr, "GET", "/api/subjects", 200, la, user, role)
            return

        if kind == "curso":
            c = self.course()
            if day_mat_down:
                self.emit(t, "gateway", gw, tr, "GET", f"/api/courses/{c}", 503, r.randint(2000, 4200), user, role, err="ModuloNoDisponible")
                return
            la = self.lat(LAT["mat_get"], s)
            self.emit(t, "gateway", gw, tr, "GET", f"/api/courses/{c}", 200, la + r.randint(6, 14), user, role)
            self.emit(t + 4, "materias", "mat-1", tr, "GET", f"/api/courses/{c}", 200, la, user, role)
            return

        if kind == "detalle" and not staff:
            la = self.lat(LAT["est_get"] + LAT["ins_list"] + LAT["mat_get"], s)
            self.emit(t, "gateway", gw, tr, "GET", f"/api/students/{i + 1}/detalle", 200, la + r.randint(10, 24), user, role)
            self.emit(t + 4, "estudiantes", "est-1", tr, "GET", f"/api/students/{i + 1}", 200, self.lat(LAT["est_get"], s), user, role)
            self.emit(t + 8, "inscripciones", f"ins-{r.randint(1, 2)}", tr, "GET", "/api/enrollments", 200,
                      self.lat(LAT["ins_list"], s), user, role, query=f"studentId={i + 1}")
            for _, c in self.enr[i][:2]:
                self.emit(t + 12, "materias", "mat-1", tr, "GET", f"/api/courses/{c}", 200, self.lat(LAT["mat_get"], s), user, role)
            return

        if kind == "pdf":
            c = self.course()
            la = self.lat(LAT["pdf"], s)
            self.emit(t, "gateway", gw, tr, "GET", f"/api/subjects/{c}/pdf-url", 200, la + 12, user, role)
            self.emit(t + 4, "materias", "mat-1", tr, "GET", f"/api/subjects/{c}/pdf-url", 200, la, user, role)
            return

        if kind == "foto" and not staff:
            la = self.lat(LAT["foto"], s)
            self.emit(t, "gateway", gw, tr, "POST", f"/api/students/{i + 1}/photo", 200, la + 15, user, role)
            self.emit(t + 4, "estudiantes", "est-1", tr, "POST", f"/api/students/{i + 1}/photo", 200, la, user, role, body="<no-json>")
            return

        if kind == "notas" and not staff:
            la = self.lat(LAT["notas"], s)
            self.emit(t, "gateway", gw, tr, "GET", "/api/grades", 200, la + 12, user, role, query=f"studentId={i + 1}")
            self.emit(t + 4, "inscripciones", f"ins-{r.randint(1, 2)}", tr, "GET", "/api/grades", 200, la, user, role, query=f"studentId={i + 1}")
            return

        if kind == "cancelar" and not staff:
            if not self.enr[i]:
                return
            eid, c = self.enr[i].pop(r.randrange(len(self.enr[i])))
            self.seats[c] += 1
            self.done[i] = max(0, self.done[i] - 1)
            la = self.lat(LAT["ins_put"], s)
            body = {"studentId": i + 1, "courseId": c, "period": PERIOD, "status": "CANCELLED", "reason": "Cancelación solicitada por el estudiante"}
            self.emit(t, "gateway", gw, tr, "PUT", f"/api/enrollments/{eid}", 200, la + 14, user, role)
            self.emit(t + 4, "inscripciones", f"ins-{r.randint(1, 2)}", tr, "PUT", f"/api/enrollments/{eid}", 200, la, user, role, body=body)
            return

        if kind == "inscribir" and not staff:
            self.enroll(t, i, data, tr, gw, user, role, s)
            return

        if kind == "staff_curso":
            c = self.course()
            m, p = ("POST", "/api/courses") if r.random() < 0.3 else ("PUT", f"/api/courses/{c}")
            la = self.lat(LAT["mat_get"] * 2, s)
            body = {"subjectId": r.randint(1, 60), "teacherId": r.randint(1, self.teachers), "period": PERIOD, "capacity": r.randint(25, 55)}
            self.emit(t, "gateway", gw, tr, m, p, 201 if m == "POST" else 200, la + 12, user, role)
            self.emit(t + 4, "materias", "mat-1", tr, m, p, 201 if m == "POST" else 200, la, user, role, body=body)
            return

        if kind == "staff_notas":
            gid = r.randint(1, 40000)
            la = self.lat(LAT["ins_put"], s)
            self.emit(t, "gateway", gw, tr, "PUT", f"/api/grades/{gid}", 200, la + 12, user, role)
            self.emit(t + 4, "inscripciones", f"ins-{r.randint(1, 2)}", tr, "PUT", f"/api/grades/{gid}", 200, la, user, role,
                      body={"value": round(r.uniform(1.5, 5.0), 1), "comment": "observación libre del docente"})
            return
        # acciones que no aplican al personal: se ignoran

    def enroll(self, t, i, data, tr, gw, user, role, s):
        r = self.r
        if self.done[i] >= self.target[i] and data and data.get("ventana"):
            self.cnt["inscribir_omitido"] += 1
            return
        c = data["curso"] if data else self.course()
        key = uuid.UUID(int=r.getrandbits(128)).hex[:16]
        body = {"studentId": i + 1, "courseId": c, "period": PERIOD, "status": "ACTIVE", "reason": "Inscripción semestre"}
        ins = f"ins-{r.randint(1, 2)}"

        # a) fallo de un módulo (503): más probable con la carga alta
        if r.random() < 0.0005 + 0.06 * s ** 3:
            lat = r.randint(2000, 4300)
            self.emit(t, "gateway", gw, tr, "POST", "/api/enrollments", 503, lat + 15, user, role, idem=key, err="ModuloNoDisponible")
            self.emit(t + 5, "inscripciones", ins, tr, "POST", "/api/enrollments", 503, lat, user, role, body=body, idem=key, err="ModuloNoDisponible")
            return
        # b) referencia inválida (422): estudiante o curso que ya no existe / inactivo
        if r.random() < 0.004:
            la = self.lat(LAT["est_get"] + 12, s)
            self.emit(t, "gateway", gw, tr, "POST", "/api/enrollments", 422, la + 15, user, role, idem=key, err="ReferenciaInvalida")
            self.emit(t + 5, "inscripciones", ins, tr, "POST", "/api/enrollments", 422, la, user, role, body=body, idem=key, err="ReferenciaInvalida")
            self.emit(t + 8, "estudiantes", "est-1", tr, "GET", f"/api/students/{i + 1}", 404, la // 2 + 1, user, role)
            return
        # c) validación contra Estudiantes y Materias, y descuento del cupo
        la_val = self.lat(LAT["est_get"] + LAT["mat_get"], s)
        la = la_val + self.lat(LAT["ins_post"], s)
        has_seat = self.seats[c] > 0
        already = any(cc == c for _, cc in self.enr[i])
        if already:
            st, err = 409, "InscripcionDuplicada"
        elif not has_seat:
            st, err = 409, "CupoAgotado"
        else:
            st, err = 201, None
        self.emit(t, "gateway", gw, tr, "POST", "/api/enrollments", st, la + 15, user, role, idem=key, err=err)
        self.emit(t + 5, "inscripciones", ins, tr, "POST", "/api/enrollments", st, la, user, role, body=body, idem=key, err=err)
        self.emit(t + 8, "estudiantes", "est-1", tr, "GET", f"/api/students/{i + 1}", 200, self.lat(LAT["est_get"], s), user, role)
        self.emit(t + 12, "materias", "mat-1", tr, "GET", f"/api/courses/{c}", 200, self.lat(LAT["mat_get"], s), user, role)
        if st == 201:
            self.seats[c] -= 1
            self.enr[i].append((self.next_enr, c))
            self.next_enr += 1
            self.done[i] += 1
            # reintento de red / doble clic con la MISMA Idempotency-Key: se devuelve el resultado anterior
            if r.random() < 0.02 + 0.06 * s:
                tr2, t2 = self.tid(), t + r.randint(800, 3000)
                self.emit(t2, "gateway", gw, tr2, "POST", "/api/enrollments", 201, r.randint(14, 40), user, role, idem=key, err="IdempotentReplay")
                self.emit(t2 + 3, "inscripciones", ins, tr2, "POST", "/api/enrollments", 201, r.randint(8, 25), user, role, body=body, idem=key, err="IdempotentReplay")
                self.cnt["replay"] += 1

    # ------------------------------------------------------------------ bucle principal
    def go(self):
        a = self.a
        self.raw = Path(a.root) / "raw"
        self.raw.mkdir(parents=True, exist_ok=True)
        t_start = time.time()
        peak = (0, None)
        daily = []
        for day in range(a.days):
            ev, ename = self.plan_day(day)
            ev.sort(key=lambda e: e[0])
            per_min = Counter(e[0] // 60000 for e in ev)
            date = self.d0 + timedelta(days=day)
            inc_a = inc_b = None
            if day == INCIDENT_DAY:
                base = int((date + COT).timestamp() * 1000) + int(INCIDENT_START_COT * 3600 * 1000)
                inc_a, inc_b = base, base + INCIDENT_MIN * 60000
            for (t, kind, i, data) in ev:
                rpm = per_min[t // 60000]
                down = inc_a is not None and inc_a <= t < inc_b
                self.run(t, kind, i, data, rpm, down)
            for fh in self.files.values():
                fh.close()
            self.files = {}
            mx = max(per_min.values()) if per_min else 0
            daily.append((date.strftime("%Y-%m-%d"), ename, len(ev), mx))
            if mx > peak[0]:
                peak = (mx, date.strftime("%Y-%m-%d"))
            if (day + 1) % 20 == 0 or day == a.days - 1:
                print(f"  día {day + 1:>3}/{a.days}  {date:%Y-%m-%d}  {ename:<15} eventos={len(ev):>6,}  líneas acumuladas={self.lines:>10,}", flush=True)
        return time.time() - t_start, peak, daily


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default="datalake_sim")
    ap.add_argument("--start", default="2026-02-01", help="debe ser DOMINGO (semana 0 = preparación)")
    ap.add_argument("--days", type=int, default=181)
    ap.add_argument("--students", type=int, default=3000)
    ap.add_argument("--seed", type=int, default=42)
    a = ap.parse_args()
    if datetime.strptime(a.start, "%Y-%m-%d").weekday() != 6:
        print("Aviso: --start no es domingo; el calendario académico asume que el día 0 es domingo.")
    print(f"Simulando {a.days} días desde {a.start} para {a.students} estudiantes (seed={a.seed}) en {a.root}/raw")
    sim = Sim(a)
    secs, peak, daily = sim.go()

    summary = {
        "generado": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "parametros": {"start": a.start, "days": a.days, "students": a.students, "seed": a.seed,
                       "capacidad_nominal_rpm": CAP_RPM, "cursos": N_COURSES},
        "lineas_totales": sim.lines,
        "segundos": round(secs, 1),
        "acciones": dict(sim.cnt),
        "pico_peticiones_por_minuto": {"valor": peak[0], "dia": peak[1]},
        "cache_hit_pct": round(100 * sim.cache_hits / max(1, sim.cache_total), 1),
        "inscripciones_creadas": sim.next_enr - 1,
        "cupos_restantes": sum(sim.seats.values()),
        "cupos_totales": sum(sim.cap.values()),
    }
    Path(a.root).mkdir(parents=True, exist_ok=True)
    json.dump(summary, open(Path(a.root) / "simulacion_resumen.json", "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print(f"\nListo: {sim.lines:,} líneas en {secs:.0f} s | pico: {peak[0]} peticiones/min el {peak[1]} | "
          f"inscripciones creadas: {sim.next_enr - 1:,} | resumen: {a.root}/simulacion_resumen.json")
    print("Siguiente: python collector.py --root", a.root, "--chunk-rows 50000")


if __name__ == "__main__":
    main()
