#!/usr/bin/env python3
"""
Genera peticiones sintéticas de su sistema, tal como las emitiría un middleware de logging:
una línea JSON por petición, UN registro por módulo que participa (Gateway y cada servicio),
todos con el mismo trace_id.

Sirve para practicar el recolector SIN depender de su sistema desplegado.
Incluye a propósito: cuerpos con contraseñas y correos (el colector debe limpiarlos),
registros sucios, un incidente (módulo caído) y el caso del ÚLTIMO CUPO concurrente.

  python generate_requests.py --root datalake --start 2026-11-16 --days 3 --sessions-per-day 1500 --seed 7
"""
import argparse, json, random, uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

HOUR_W = [1,1,1,1,1,2,4,8,12,12,11,9,6,8,11,12,10,7,4,3,2,2,1,1]
INST = {"gateway": ["gw-1", "gw-2"], "estudiantes": ["est-1"], "materias": ["mat-1"],
        "inscripciones": ["ins-1"], "auth": ["auth-1"]}


class Gen:
    def __init__(self, seed):
        self.r = random.Random(seed)
        self.rows = []

    def tid(self):
        return "%016x" % self.r.getrandbits(64)

    def emit(self, ts, service, trace, method, path, status, latency, user, role, body=None,
             query=None, idem=None, err=None, resp=None, route=None):
        self.rows.append({
            "ts": ts.strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (ts.microsecond // 1000),
            "service": service, "instance": self.r.choice(INST[service]), "trace_id": trace,
            "method": method, "path": path, "query": query, "status": status, "latency_ms": latency,
            "user_id": user, "role": role, "idempotency_key": idem, "error_type": err,
            "request_body": body, "response_body": resp,
        })

    def session(self, t0, incident):
        r = self.r
        uid = r.randint(1, 300)
        role = "estudiante" if uid > 15 else ("docente" if uid > 3 else "admin")
        t = t0

        # 1. login
        tr = self.tid(); ok = r.random() > 0.08
        lat = r.randint(60, 140)
        body = {"usuario": f"est{uid}@uptc.edu.co", "password": "Clave" + str(r.randint(100, 999))}
        if r.random() < 0.003:
            body["token"] = "eyJhbGciOiJIUzI1NiJ9." + uuid.uuid4().hex
        self.emit(t, "gateway", tr, "POST", "/api/auth/login", 200 if ok else 401, lat + 15, uid, role, body,
                  err=None if ok else "CredencialesInvalidas")
        self.emit(t, "auth", tr, "POST", "/auth/login", 200 if ok else 401, lat, uid, role, body,
                  err=None if ok else "CredencialesInvalidas")
        if not ok:
            return
        t += timedelta(seconds=r.randint(1, 5))

        # 2. listar materias
        tr = self.tid(); hit = r.random() < 0.72
        mat_down = incident(t)
        st = 503 if mat_down and not hit else 200
        lat = r.randint(2, 12) if hit else (r.randint(3000, 8000) if st == 503 else r.randint(40, 120))
        self.emit(t, "gateway", tr, "GET", "/api/materias", 502 if st == 503 else 200, lat + 8, uid, role,
                  err="ModuloNoDisponible" if st == 503 else None, resp={"cache": "HIT" if hit else "MISS"})
        if not hit:
            self.emit(t, "materias", tr, "GET", "/cursos", st, lat, uid, role,
                      err="TimeoutBaseDatos" if st == 503 else None)
        if st == 503:
            return
        t += timedelta(seconds=r.randint(2, 20))

        # 3. detalle del estudiante (recorre varios módulos)
        if r.random() < 0.6:
            tr = self.tid()
            self.emit(t, "gateway", tr, "GET", f"/api/estudiantes/{uid}/detalle", 200, r.randint(90, 190), uid, role)
            self.emit(t, "estudiantes", tr, "GET", f"/estudiantes/{uid}", 200, r.randint(15, 50), uid, role)
            self.emit(t, "inscripciones", tr, "GET", "/inscripciones", 200, r.randint(15, 50), uid, role,
                      query=f"estudianteId={uid}")
            self.emit(t, "materias", tr, "GET", "/cursos/ids", 200, r.randint(15, 40), uid, role)
            t += timedelta(seconds=r.randint(5, 40))

        # 4. inscribir
        if r.random() < 0.35:
            tr = self.tid(); key = uuid.uuid4().hex[:12]
            x = r.random(); curso = r.randint(8, 40)
            est = uid if x > 0.05 else 90000 + r.randint(1, 999)
            if x < 0.05:
                st, err = 404, "EstudianteNoExiste"
            elif x < 0.17:
                st, err = 409, "CupoAgotado"
            else:
                st, err = 201, None
            body = {"estudianteId": est, "cursoId": curso, "correo": f"est{uid}@uptc.edu.co"}
            lat = r.randint(80, 200)
            self.emit(t, "gateway", tr, "POST", "/api/inscripciones", st, lat + 15, uid, role, body, idem=key, err=err)
            self.emit(t, "inscripciones", tr, "POST", "/inscripciones", st, lat, uid, role, body, idem=key, err=err)

        # 5. subir foto (cuerpo binario: no debe guardarse)
        if r.random() < 0.04:
            tr = self.tid()
            self.emit(t + timedelta(seconds=3), "gateway", tr, "POST", f"/api/estudiantes/{uid}/foto", 200,
                      r.randint(200, 600), uid, role, f"<multipart {r.randint(80000, 900000)} bytes>")

    def ultimo_cupo(self, t0, curso=7, n=20):
        """20 estudiantes piden a la vez el único cupo del curso 7: gana uno, 19 reciben 409."""
        r = self.r
        winner = r.randrange(n)
        win_key = None
        for i in range(n):
            uid = r.randint(100, 300)
            tr = self.tid(); key = uuid.uuid4().hex[:12]
            t = t0 + timedelta(milliseconds=r.randint(0, 300))
            st, err = (201, None) if i == winner else (409, "CupoAgotado")
            if i == winner:
                win_key = (t, uid, key)
            body = {"estudianteId": uid, "cursoId": curso}
            lat = r.randint(90, 180)
            self.emit(t, "gateway", tr, "POST", "/api/inscripciones", st, lat + 15, uid, "estudiante", body, idem=key, err=err)
            self.emit(t, "inscripciones", tr, "POST", "/inscripciones", st, lat, uid, "estudiante", body, idem=key, err=err)
        # reintento de red del ganador con la misma clave de idempotencia
        t, uid, key = win_key
        tr = self.tid(); t2 = t + timedelta(seconds=2)
        body = {"estudianteId": uid, "cursoId": curso}
        self.emit(t2, "gateway", tr, "POST", "/api/inscripciones", 200, 40, uid, "estudiante", body, idem=key, err="IdempotentReplay")
        self.emit(t2, "inscripciones", tr, "POST", "/inscripciones", 200, 12, uid, "estudiante", body, idem=key, err="IdempotentReplay")

    def write(self, root):
        by = {}
        for row in self.rows:
            d = row["ts"]
            by.setdefault((row["instance"], d[:10].replace("-", ""), d[11:13]), []).append(row)
        raw = Path(root) / "raw"
        raw.mkdir(parents=True, exist_ok=True)
        dirty = 0
        for (inst, day, hh), rows in sorted(by.items()):
            rows.sort(key=lambda x: x["ts"])
            with open(raw / f"{inst}-{day}-{hh}.jsonl", "w", encoding="utf-8") as f:
                for row in rows:
                    p = self.r.random()
                    if p < 0.0015:
                        f.write(json.dumps(row)[:-9] + "\n"); dirty += 1          # JSON roto
                    elif p < 0.003:
                        row = dict(row); row.pop("ts"); f.write(json.dumps(row) + "\n"); dirty += 1  # sin ts
                    else:
                        f.write(json.dumps(row, ensure_ascii=False) + "\n")
        return len(self.rows), len(by), dirty


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default="datalake")
    ap.add_argument("--start", default="2026-11-16")
    ap.add_argument("--days", type=int, default=3)
    ap.add_argument("--sessions-per-day", type=int, default=1500)
    ap.add_argument("--seed", type=int, default=7)
    a = ap.parse_args()
    g = Gen(a.seed)
    d0 = datetime.strptime(a.start, "%Y-%m-%d").replace(tzinfo=timezone.utc)
    for di in range(a.days):
        day = d0 + timedelta(days=di)
        inc = (lambda t, di=di: di == 1 and 14 <= t.hour < 15 and t.minute < 20)
        for _ in range(a.sessions_per_day):
            h = g.r.choices(range(24), HOUR_W)[0]
            t0 = day + timedelta(hours=h, minutes=g.r.randint(0, 59), seconds=g.r.randint(0, 59),
                                 milliseconds=g.r.randint(0, 999))
            g.session(t0, inc)
        if di == min(2, a.days - 1):
            g.ultimo_cupo(day + timedelta(hours=10, minutes=0, seconds=0))
    n, files, dirty = g.write(a.root)
    print(f"Registros: {n:,} en {files} archivos | sucios inyectados: {dirty} | destino: {a.root}/raw")


if __name__ == "__main__":
    main()
