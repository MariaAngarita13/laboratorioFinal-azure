#!/usr/bin/env python3
"""
Prueba A2 de la guía de consistencia: 20 solicitudes simultáneas por el ÚLTIMO cupo.

Qué hace:
  1. Inicia sesión como ADMIN.
  2. Crea un curso con capacidad 1 y 20 estudiantes nuevos (así no depende de datos previos).
  3. Lanza 20 POST /api/enrollments al mismo tiempo (una barrera los libera a la vez).
  4. Resultado esperado: 1 respuesta 201 y 19 con 409; el cupo nunca queda negativo.
  5. Repite la inscripción ganadora con la MISMA Idempotency-Key: debe devolver la misma
     inscripción (cabecera Idempotent-Replayed: true) y no crear otra.

Solo usa la librería estándar de Python. Uso:
  python prueba_ultimo_cupo.py                      # contra http://localhost:8080
  python prueba_ultimo_cupo.py https://api-gateway.<tu-entorno>.azurecontainerapps.io
"""
import json
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080").rstrip("/")
ADMIN_USER = "admin@uptc.edu.co"
ADMIN_PASS = "Admin123*"
PERIOD = "2026-2"
N = 20


def call(method, path, body=None, token=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            raw = resp.read().decode() or "null"
            return resp.status, json.loads(raw), dict(resp.headers)
    except urllib.error.HTTPError as e:
        raw = e.read().decode() or "null"
        try:
            parsed = json.loads(raw)
        except ValueError:
            parsed = raw
        return e.code, parsed, dict(e.headers)


def main():
    print(f"Gateway: {BASE}")
    status, auth, _ = call("POST", "/api/auth/login", {"username": ADMIN_USER, "password": ADMIN_PASS})
    if status != 200:
        sys.exit(f"No se pudo iniciar sesión ({status}): {auth}")
    token = auth["token"]

    status, course, _ = call("POST", "/api/courses", {
        "subjectId": 1, "teacherId": 1, "schedule": "Prueba cupo 8:00-10:00",
        "period": PERIOD, "capacity": 1}, token)
    if status != 201:
        sys.exit(f"No se pudo crear el curso ({status}): {course}")
    course_id = course["id"]
    print(f"Curso {course_id} creado con capacidad 1")

    run = uuid.uuid4().hex[:8]
    student_ids = []
    for i in range(N):
        status, st, _ = call("POST", "/api/students", {
            "firstName": "Prueba", "lastName": f"Cupo{i:02d}",
            "email": f"cupo.{run}.{i:02d}@uptc.edu.co", "programId": 1}, token)
        if status != 201:
            sys.exit(f"No se pudo crear el estudiante {i} ({status}): {st}")
        student_ids.append(st["id"])
    print(f"{N} estudiantes creados")

    results = [None] * N
    keys = [str(uuid.uuid4()) for _ in range(N)]
    barrier = threading.Barrier(N)

    def worker(i):
        barrier.wait()  # todos disparan al mismo tiempo
        t0 = time.time()
        code, body, hdrs = call("POST", "/api/enrollments", {
            "studentId": student_ids[i], "courseId": course_id, "period": PERIOD},
            token, {"Idempotency-Key": keys[i]})
        results[i] = (code, body, hdrs, int((time.time() - t0) * 1000))

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(N)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    counts = Counter(r[0] for r in results)
    print(f"\nRespuestas: {dict(sorted(counts.items()))}")
    for i, (code, body, _, ms) in enumerate(results):
        detail = body.get("message", "") if isinstance(body, dict) else body
        print(f"  estudiante {student_ids[i]:>4} -> {code}  {ms:>5} ms  {detail}")

    status, page, _ = call("GET", f"/api/enrollments?courseId={course_id}&status=ACTIVE&unpaged=true", token=token)
    items = page.get("content", []) if isinstance(page, dict) else []
    active = len(items)

    ok_one = counts.get(201, 0) == 1 and counts.get(409, 0) == N - 1
    ok_db = active == 1
    print(f"\nInscripciones ACTIVE en el curso {course_id}: {active} (esperado 1)")
    print("A2 cupo atómico:", "PASA ✔" if ok_one and ok_db else "FALLA ✘")

    # --- Idempotencia: repetir la solicitud ganadora con la misma clave
    winner = next((i for i, r in enumerate(results) if r[0] == 201), None)
    ok_idem = False
    if winner is not None:
        first_id = results[winner][1]["id"]
        code, body, hdrs = call("POST", "/api/enrollments", {
            "studentId": student_ids[winner], "courseId": course_id, "period": PERIOD},
            token, {"Idempotency-Key": keys[winner]})
        replayed = {k.lower(): v for k, v in hdrs.items()}.get("idempotent-replayed") == "true"
        status, page, _ = call("GET", f"/api/enrollments?courseId={course_id}&status=ACTIVE&unpaged=true", token=token)
        total_after = len(page.get("content", [])) if isinstance(page, dict) else -1
        ok_idem = code == 201 and body.get("id") == first_id and replayed and total_after == 1
        print(f"\nRepetición con la misma Idempotency-Key -> {code}, id {body.get('id')} (original {first_id}), "
              f"Idempotent-Replayed={replayed}, inscripciones ACTIVE={total_after}")
    print("A2 idempotencia:", "PASA ✔" if ok_idem else "FALLA ✘")

    sys.exit(0 if (ok_one and ok_db and ok_idem) else 1)


if __name__ == "__main__":
    main()
