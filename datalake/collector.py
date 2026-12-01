import argparse
import hashlib
import json
import os
import re
import shutil
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

import pyarrow as pa
import pyarrow.dataset as ds


SALT = os.environ.get("LOG_SALT", "").strip()

REQUIRED = ["ts", "service", "trace_id", "method", "path", "status"]

SENSITIVE_RE = re.compile(
    r'("(?:password|contrasena|clave|token|authorization|access_token|refresh_token|documento|cedula|correo|email|telefono)"\s*:\s*)"[^"]*"?',
    re.I
)

MAIL_RE = re.compile(r"[\w.+-]+@[\w-]+\.[\w.-]+")
JWT_RE = re.compile(r"eyJ[\w-]+\.[\w-]+(\.[\w-]*)?")
ID_SEG = re.compile(r"(?<=/)(\d+|[0-9a-f]{12,})(?=/|$)")

PART = [
    ("year", pa.string()),
    ("month", pa.string()),
    ("day", pa.string()),
    ("service", pa.string())
]

DATA = [
    ("ts", pa.timestamp("ms", tz="UTC")),
    ("trace_id", pa.string()),
    ("instance", pa.string()),
    ("method", pa.string()),
    ("route", pa.string()),
    ("path", pa.string()),
    ("query", pa.string()),
    ("status", pa.int16()),
    ("latency_ms", pa.int32()),
    ("user_hash", pa.string()),
    ("role", pa.string()),
    ("idempotency_key", pa.string()),
    ("estudiante_id", pa.int64()),
    ("curso_id", pa.int64()),
    ("error_type", pa.string()),
    ("cache", pa.string()),
    ("body_kind", pa.string()),
    ("body_truncated", pa.bool_()),
    ("request_body", pa.string()),
]

SCHEMA = pa.schema(PART + DATA)


def scrub_line(line):
    """Limpia una línea cruda antes de guardarla en cuarentena."""
    line = SENSITIVE_RE.sub(r'\1"<redactado>"', line)
    line = MAIL_RE.sub("<correo>", line)
    return JWT_RE.sub("<token>", line)[:2000]


def h(value):
    """Genera un hash estable con una clave secreta."""
    if len(SALT) < 32:
        raise RuntimeError(
            "LOG_SALT debe tener al menos 32 caracteres. "
            "Configura la variable de entorno antes de ejecutar el recolector."
        )

    return hashlib.sha256(
        f"{SALT}:{value}".encode("utf-8")
    ).hexdigest()[:12]


def route_of(path):
    """Normaliza identificadores presentes en las rutas."""
    return ID_SEG.sub("{id}", path)


def to_int(value):
    try:
        return int(value) if value is not None else None
    except (ValueError, TypeError):
        return None


def scrub(obj, banned):
    """Elimina claves prohibidas a cualquier profundidad."""
    if isinstance(obj, dict):
        return {
            k: scrub(v, banned)
            for k, v in obj.items()
            if k.lower() not in banned
        }

    if isinstance(obj, list):
        return [scrub(v, banned) for v in obj]

    return obj


def build_body(rec, route, policy):
    """Devuelve (body_kind, body_truncated, request_body_str)."""

    body = rec.get("request_body")

    if body is None:
        return "none", False, None

    if not isinstance(body, dict):
        return "binary", False, None

    banned = {
        k.lower()
        for k in policy["campos_prohibidos_siempre"]
    }

    allowed = policy["permitidos"].get(
        f'{rec["method"]} {route}', []
    )

    kept = {
        k: v
        for k, v in body.items()
        if k in allowed and k.lower() not in banned
    }

    kept = scrub(kept, banned)

    for key in policy.get("pseudonimizar_campos", []):
        if key in kept and kept[key] is not None:
            kept[key] = h(str(kept[key]))

    if not kept:
        return "none", False, None

    serialized = json.dumps(
        kept,
        ensure_ascii=False,
        sort_keys=True
    )

    limit = policy["max_body_chars"]

    return (
        "json",
        len(serialized) > limit,
        serialized[:limit]
    )


def process_record(rec, policy):
    """Transforma un registro JSONL en un registro seguro."""

    for field in REQUIRED:
        if field not in rec:
            raise ValueError(f"Falta el campo obligatorio: {field}")

    path = rec["path"]
    route = route_of(path)

    body_raw = (
        rec.get("request_body")
        if isinstance(rec.get("request_body"), dict)
        else {}
    )

    est = to_int(
        body_raw.get("studentId")
        or body_raw.get("estudianteId")
    )

    cur = to_int(
        body_raw.get("courseId")
        or body_raw.get("cursoId")
    )

    query_string = rec.get("query") or ""

    if est is None:
        match = re.search(
            r"(?:studentId|estudianteId)=(\d+)",
            query_string
        )
        if match:
            est = to_int(match.group(1))

    if cur is None:
        match = re.search(
            r"(?:courseId|cursoId)=(\d+)",
            query_string
        )
        if match:
            cur = to_int(match.group(1))

    kind, truncated, body = build_body(
        rec,
        route,
        policy
    )

    response = (
        rec.get("response_body")
        if isinstance(rec.get("response_body"), dict)
        else {}
    )

    user_id = rec.get("user_id")
    original_key = rec.get("idempotency_key")

    return {
        "ts": datetime.fromisoformat(
    rec["ts"].replace("Z", "+00:00")
).astimezone(timezone.utc),
        "service": rec["service"],
        "year": str(rec["ts"][:4]),
        "month": str(rec["ts"][5:7]),
        "day": str(rec["ts"][8:10]),

        "trace_id": rec["trace_id"],
        "instance": rec.get("instance"),
        "method": rec["method"],
        "route": route,

        # No se conserva la ruta original ni los parámetros.
        "path": route,
        "query": None,

        "status": to_int(rec["status"]),
        "latency_ms": to_int(rec.get("latency_ms")),

        "user_hash": h(str(user_id)) if user_id is not None else None,
        "role": rec.get("role"),

        # Se conserva la capacidad de detectar claves repetidas
        # sin almacenar la clave original.
        "idempotency_key": (
            h("idempotency:" + str(original_key))
            if original_key
            else None
        ),

        "estudiante_id": est,
        "curso_id": cur,

        "error_type": rec.get("error_type"),
        "cache": response.get("cache"),

        "body_kind": kind,
        "body_truncated": truncated,
        "request_body": body,
    }


def load_policy(root):
    policy_path = root / "redaction_policy.json"

    if not policy_path.exists():
        raise FileNotFoundError(
            f"No se encontró la política: {policy_path}"
        )

    with open(policy_path, "r", encoding="utf-8") as file:
        return json.load(file)


def process_file(file_path, root, policy, keep_processed=False):
    """Procesa un archivo JSONL y genera registros para Parquet."""

    records = []
    quarantine = []

    with open(file_path, "r", encoding="utf-8-sig") as file:
        for line_number, line in enumerate(file, start=1):
            try:
                rec = json.loads(line)

                clean_record = process_record(rec, policy)
                records.append(clean_record)

            except Exception:
                quarantine.append({
                    "file": file_path.name,
                    "line": line_number,
                    "raw": scrub_line(line)
                })

    if quarantine:
        quarantine_dir = root / "quarantine"
        quarantine_dir.mkdir(parents=True, exist_ok=True)

        quarantine_file = (
            quarantine_dir /
            f"{file_path.stem}_quarantine.jsonl"
        )

        with open(
            quarantine_file,
            "a",
            encoding="utf-8"
        ) as file:
            for item in quarantine:
                file.write(
                    json.dumps(item, ensure_ascii=False) + "\n"
                )

    if records:
        table = pa.Table.from_pylist(
            records,
            schema=SCHEMA
        )

        output_dir = root / "lake"
        output_dir.mkdir(parents=True, exist_ok=True)

        ds.write_dataset(
            table,
            base_dir=str(output_dir),
            format="parquet",
            partitioning=["year", "month", "day", "service"],
            partitioning_flavor="hive",
            existing_data_behavior="overwrite_or_ignore",
            basename_template=f"{uuid.uuid4().hex}-{{i}}.parquet",
            file_options=ds.ParquetFileFormat().make_write_options(
                compression="zstd"
            )
        )

    if not keep_processed:
        file_path.unlink()

    return len(records), len(quarantine)


def main():
    parser = argparse.ArgumentParser(
        description="Recolector y anonimización del Data Lake"
    )

    parser.add_argument(
        "--root",
        default="datalake",
        help="Directorio raíz del Data Lake"
    )

    parser.add_argument(
        "--min-age-minutes",
        type=int,
        default=2,
        help="Antigüedad mínima de los archivos RAW"
    )

    parser.add_argument(
        "--keep-processed",
        action="store_true",
        help="Conservar archivos RAW después del procesamiento"
    )

    args = parser.parse_args()

    if len(SALT) < 32:
        parser.error(
            "LOG_SALT no está configurada o tiene menos de 32 caracteres."
        )

    root = Path(args.root)

    raw_dir = root / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)

    policy = load_policy(root)

    cutoff = time.time() - args.min_age_minutes * 60

    files = [
        file
        for file in raw_dir.glob("*.jsonl")
        if file.is_file() and file.stat().st_mtime <= cutoff
    ]

    if not files:
        print("No hay archivos RAW pendientes de procesar.")
        return

    total_processed = 0
    total_quarantined = 0

    for file_path in files:
        try:
            processed, quarantined = process_file(
                file_path,
                root,
                policy,
                args.keep_processed
            )

            total_processed += processed
            total_quarantined += quarantined

            print(
                f"{file_path.name}: "
                f"{processed} registros procesados, "
                f"{quarantined} en cuarentena."
            )

        except Exception as error:
            print(
                f"Error procesando {file_path.name}: {error}"
            )

    print("\nResumen del recolector")
    print(f"Registros procesados: {total_processed}")
    print(f"Registros en cuarentena: {total_quarantined}")


if __name__ == "__main__":
    main()