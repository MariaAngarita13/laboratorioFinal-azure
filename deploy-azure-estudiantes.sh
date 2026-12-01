#!/usr/bin/env bash
# =============================================================================
# Laboratorio 4 (Sistemas Distribuidos, UPTC) - Despliegue en Azure for Students
# Elige SOLO una región donde esté permitido desplegar Y existan todos los servicios.
#
# Uso (desde la carpeta que contiene api-gateway-main, frontend, etc. = lab4-subir):
#   bash deploy-azure-estudiantes.sh check    # solo diagnostica regiones (no crea nada)
#   bash deploy-azure-estudiantes.sh all      # región + infraestructura + imágenes + apps
#   bash deploy-azure-estudiantes.sh images   # reconstruye imágenes y actualiza las apps
#   bash deploy-azure-estudiantes.sh status   # muestra URLs y salud
#   bash deploy-azure-estudiantes.sh delete   # borra TODO (deja de gastar crédito)
#
# Variables opcionales:
#   REGION=spaincentral        fuerza una región (debe estar permitida en tu suscripción)
#   MIN_REPLICAS=1             réplicas mínimas por app (1 = sin arranque en frío; 0 = ahorra crédito)
#   RESOURCE_GROUP=rg-...      nombre del grupo de recursos
#   FORCE_DOCKER=1             no intentar ACR Tasks; construir con Docker local
# =============================================================================
set -e

say() { echo; echo "▶ $*"; }
die() { echo "❌ $*" >&2; exit 1; }
# az en modo tsv, sin CRLF (Git Bash en Windows) y sin ruido en stderr
q() { az "$@" -o tsv 2>/dev/null | tr -d '\r'; }
norm() { tr '[:upper:]' '[:lower:]' | tr -d ' \r'; }
rand() { LC_ALL=C tr -dc "$1" </dev/urandom | head -c "$2"; }

# Ubicarse en la carpeta del proyecto
[ -d api-gateway-main ] || { [ -d ../api-gateway-main ] && cd ..; } || true
[ -d api-gateway-main ] || { cd "$(dirname "$0")" 2>/dev/null || true; }
[ -d api-gateway-main ] || die "Ejecuta este script dentro de la carpeta lab4-subir (la que contiene api-gateway-main/ y frontend/)."

RG="${RESOURCE_GROUP:-rg-distribuidos-lab4}"
ENV_NAME="${CONTAINER_APP_ENV:-cae-distribuidos-lab4}"
MIN_REPLICAS="${MIN_REPLICAS:-1}"
DB_ADMIN_USER="dbadmin"
SERVICES="auth-service students-service subjects-service enrollments-service api-gateway frontend"
STATE_FILE=".lab4-azure.state"

SUFFIX=""; DB_PASS=""; JWT_SECRET=""; LOCATION=""; PG_NAME=""; LAST_TAG=""; REDIS_LOCATION=""
GOOD=""

# ---------------------------------------------------------------- estado local
load_state() { if [ -f "$STATE_FILE" ]; then . "$STATE_FILE"; fi; }
save_kv() {
  touch "$STATE_FILE"
  grep -v "^$1=" "$STATE_FILE" > "$STATE_FILE.tmp" || true
  echo "$1=\"$2\"" >> "$STATE_FILE.tmp"
  mv "$STATE_FILE.tmp" "$STATE_FILE"
  chmod 600 "$STATE_FILE" 2>/dev/null || true
}
init_secrets() {
  if [ -z "$SUFFIX" ]; then SUFFIX=$(rand 'a-z0-9' 5); save_kv SUFFIX "$SUFFIX"; fi
  if [ -z "$DB_PASS" ]; then DB_PASS="Pg$(rand 'a-z0-9' 14)Z9"; save_kv DB_PASS "$DB_PASS"; fi
  if [ -z "$JWT_SECRET" ]; then JWT_SECRET=$(rand 'a-zA-Z0-9' 48); save_kv JWT_SECRET "$JWT_SECRET"; fi
  ACR="acrdislab4$SUFFIX"; STG="stgdislab4$SUFFIX"; REDIS="redis-dist-$SUFFIX"
}

# ------------------------------------------------------------------ preflight
preflight() {
  command -v az >/dev/null 2>&1 || die "Falta Azure CLI. Instálala (Windows: winget install Microsoft.AzureCLI) y reabre la terminal."
  az account show >/dev/null 2>&1 || die "No has iniciado sesión. Ejecuta: az login   (usa tu correo institucional de Azure for Students)"
  echo "Suscripción activa: $(q account show --query name)"
}

# --------------------------------------------------------- regiones y servicios
provider_locs() { # namespace resourceType -> regiones normalizadas (una por línea)
  q provider show --namespace "$1" --query "resourceTypes[?resourceType=='$2'].locations[]" | norm
}
has() { echo "$1" | grep -qx "$2"; }
mark() { if has "$1" "$2"; then echo "OK"; else echo "NO"; fi; }
pg_sku_ok() { az postgres flexible-server list-skus --location "$1" -o json 2>/dev/null | grep -q 'Standard_B1ms'; }

get_allowed() {
  local a r out=""
  a=$(q policy assignment list --query "[].parameters.listOfAllowedLocations.value[]" | norm | sort -u)
  if [ -z "$a" ]; then
    a=$(q policy assignment list --query "[].parameters.*.value[]" | norm | sort -u)
  fi
  for r in $a; do
    if echo "$PHYSICAL" | grep -qx "$r"; then out="$out $r"; fi
  done
  echo "$out"
}

order_regions() { # $1 = lista; regiones de buena capacidad primero
  local pref="northcentralus centralus eastus2 eastus southcentralus westus3 westus2 westus brazilsouth mexicocentral canadacentral spaincentral chilecentral"
  local out="" r
  for r in $pref; do case " $1 " in *" $r "*) out="$out $r";; esac; done
  for r in $1; do case " $out " in *" $r "*) ;; *) out="$out $r";; esac; done
  echo "$out"
}

compute_regions() {
  say "Buscando regiones permitidas en tu suscripción y con TODOS los servicios..."
  PHYSICAL=$(q account list-locations --query "[?metadata.regionType=='Physical'].name" | norm)
  local allowed candidates
  if [ -n "$REGION" ]; then
    candidates="$(echo "$REGION" | norm)"
    echo "Región forzada por REGION=$REGION"
  else
    allowed=$(get_allowed)
    if [ -n "$allowed" ]; then
      echo "Regiones que tu suscripción permite:$allowed"
      candidates=$(order_regions "$allowed")
    else
      echo "No se encontró una política de regiones; se probarán regiones comunes."
      candidates=$(order_regions "$PHYSICAL" | tr ' ' '\n' | head -13 | tr '\n' ' ')
    fi
  fi

  local PG_L ACA_L RED_L ACR_L STG_L LAW_L
  PG_L=$(provider_locs Microsoft.DBforPostgreSQL flexibleServers)
  ACA_L=$(provider_locs Microsoft.App managedEnvironments)
  RED_L=$(provider_locs Microsoft.Cache redisEnterprise)
  ACR_L=$(provider_locs Microsoft.ContainerRegistry registries)
  STG_L=$(provider_locs Microsoft.Storage storageAccounts)
  LAW_L=$(provider_locs Microsoft.OperationalInsights workspaces)

  echo
  printf "%-18s %-9s %-5s %-6s %-5s %-5s %-5s %s\n" REGION POSTGRES ACA REDIS ACR BLOB LOGS RESULTADO
  GOOD=""
  local r pg aca red acr stg law res
  for r in $candidates; do
    pg=$(mark "$PG_L" "$r")
    if [ "$pg" = "OK" ] && ! pg_sku_ok "$r"; then pg="NO"; fi
    aca=$(mark "$ACA_L" "$r"); red=$(mark "$RED_L" "$r"); acr=$(mark "$ACR_L" "$r")
    stg=$(mark "$STG_L" "$r"); law=$(mark "$LAW_L" "$r")
    if [ "$pg$aca$red$acr$stg$law" = "OKOKOKOKOKOK" ]; then res="APTA"; GOOD="$GOOD $r"; else res="descartada"; fi
    printf "%-18s %-9s %-5s %-6s %-5s %-5s %-5s %s\n" "$r" "$pg" "$aca" "$red" "$acr" "$stg" "$law" "$res"
  done
  echo
  [ -n "$GOOD" ] || die "Ninguna región permitida tiene todos los servicios. Revisa en el portal: Policy > Assignments > 'Allowed resource deployment regions', o prueba con otra cuenta/suscripción."
  echo "✅ Regiones aptas (en orden de preferencia):$GOOD"
}

# ------------------------------------------------------------- infraestructura
infra() {
  say "Registrando proveedores de Azure (la primera vez puede tardar unos minutos)..."
  for p in Microsoft.ContainerRegistry Microsoft.Cache Microsoft.Storage Microsoft.App Microsoft.OperationalInsights Microsoft.DBforPostgreSQL; do
    az provider register --namespace "$p" --wait -o none
  done
  az extension add --name containerapp --upgrade --yes >/dev/null 2>&1 || true
  az extension add --name redisenterprise --upgrade --yes >/dev/null 2>&1 || true

  set -- $GOOD
  local first="$1"

  say "Grupo de recursos: $RG"
  if ! az group show -n "$RG" -o none 2>/dev/null; then
    az group create -n "$RG" -l "$first" -o none
  fi

  # PostgreSQL es el servicio más restringido en suscripciones de estudiante: se prueba primero.
  if [ -z "$PG_NAME" ] || ! az postgres flexible-server show -g "$RG" -n "$PG_NAME" -o none 2>/dev/null; then
    PG_NAME=""
    for r in $GOOD; do
      local cand="psql-dist-$SUFFIX-$r"
      say "Probando crear PostgreSQL en '$r' (si falla, se prueba la siguiente región apta)..."
      if OUT=$(az postgres flexible-server create -g "$RG" -n "$cand" -l "$r" \
          --admin-user "$DB_ADMIN_USER" --admin-password "$DB_PASS" \
          --sku-name Standard_B1ms --tier Burstable --storage-size 32 --version 16 \
          --backup-retention 7 --public-access 0.0.0.0 --yes -o none 2>&1); then
        PG_NAME="$cand"; LOCATION="$r"
        save_kv PG_NAME "$PG_NAME"; save_kv LOCATION "$LOCATION"
        echo "   ✓ PostgreSQL creado en $LOCATION"
        break
      else
        echo "   ✗ no se pudo en $r:"; echo "$OUT" | grep -iE 'restricted|not available|disallowed|quota|error' | head -3
        az postgres flexible-server delete -g "$RG" -n "$cand" --yes -o none 2>/dev/null || true
      fi
    done
    [ -n "$PG_NAME" ] || die "PostgreSQL no se pudo crear en ninguna región apta. Prueba REGION=<otra> o revisa la cuota de tu suscripción."
  fi
  [ -n "$LOCATION" ] || die "Falta LOCATION en $STATE_FILE; bórralo y reintenta, o ejecuta con REGION=<región>."
  echo "📍 Región de trabajo: $LOCATION"

  say "Bases de datos independientes..."
  for db in students_db subjects_db enrollments_db auth_db; do
    if ! az postgres flexible-server db show -g "$RG" --server-name "$PG_NAME" --name "$db" -o none 2>/dev/null; then
  az postgres flexible-server db create -g "$RG" --server-name "$PG_NAME" --name "$db" -o none
fi
  done

  say "Storage Account (Blob privado)..."
  if ! az storage account show -n "$STG" -g "$RG" -o none 2>/dev/null; then
    az storage account create -n "$STG" -g "$RG" -l "$LOCATION" --sku Standard_LRS --kind StorageV2 \
      --allow-blob-public-access false --min-tls-version TLS1_2 -o none
  fi
  STG_CONN=$(q storage account show-connection-string -n "$STG" -g "$RG" --query connectionString)
  az storage container create --name academic-files --account-name "$STG" --connection-string "$STG_CONN" \
    --public-access off -o none

  say "Azure Container Registry..."
  if ! az acr show -n "$ACR" -g "$RG" -o none 2>/dev/null; then
    az acr create -n "$ACR" -g "$RG" -l "$LOCATION" --sku Basic --admin-enabled true -o none
  fi

  say "Azure Managed Redis (puede tardar 10-20 min)..."
  if ! az redisenterprise show --cluster-name "$REDIS" -g "$RG" -o none 2>/dev/null; then
    REDIS_OK=""
    set -- $LOCATION; local order="$LOCATION"
    for r in $GOOD; do [ "$r" = "$LOCATION" ] || order="$order $r"; done
    for r in $order; do
      echo "   Probando Redis en $r ..."
      if OUT=$(az redisenterprise create --cluster-name "$REDIS" -g "$RG" -l "$r" --sku Balanced_B0 \
          --minimum-tls-version 1.2 --public-network-access Enabled --access-keys-auth Enabled -o none 2>&1); then
        REDIS_OK="$r"; break
      else
        echo "   ✗ falló en $r:"; echo "$OUT" | grep -iE 'restricted|not available|disallowed|quota|error' | head -3
        az redisenterprise delete --cluster-name "$REDIS" -g "$RG" --yes -o none 2>/dev/null || true
      fi
    done
    [ -n "$REDIS_OK" ] || die "No se pudo crear Azure Managed Redis en ninguna región apta."
    save_kv REDIS_LOCATION "$REDIS_OK"
    if [ "$REDIS_OK" != "$LOCATION" ]; then
      echo "⚠️  Redis quedó en $REDIS_OK (otra región que el resto). Funciona, pero con más latencia."
    fi
  fi

  say "Entorno de Container Apps en $LOCATION..."
  if ! az containerapp env show -n "$ENV_NAME" -g "$RG" -o none 2>/dev/null; then
    az containerapp env create -n "$ENV_NAME" -g "$RG" -l "$LOCATION" -o none
  fi
}

# ---------------------------------------------------------------------- imágenes
dir_of() { if [ -d "./$1-main" ]; then echo "./$1-main"; else echo "./$1"; fi; }
docker_ready() { command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; }
DOCKER_LOGGED=""
docker_build_push() { # servicio carpeta
  docker_ready || die "ACR Tasks está bloqueado en tu suscripción y Docker no está disponible. Abre Docker Desktop y vuelve a ejecutar: bash $0 images"
  if [ -z "$DOCKER_LOGGED" ]; then
    echo "$ACR_PASS" | docker login "$ACR_LOGIN" -u "$ACR" --password-stdin >/dev/null
    DOCKER_LOGGED=1
  fi
  docker build --platform linux/amd64 -t "$ACR_LOGIN/$1:$TAG" -t "$ACR_LOGIN/$1:latest" "$2"
  docker push "$ACR_LOGIN/$1:$TAG"
  docker push "$ACR_LOGIN/$1:latest"
}

build_images() {
  ACR_LOGIN=$(q acr show -n "$ACR" -g "$RG" --query loginServer)
  ACR_PASS=$(q acr credential show -n "$ACR" --query "passwords[0].value")
  TAG=$(date +%Y%m%d%H%M%S); save_kv LAST_TAG "$TAG"
  local mode="tasks" s dir log rc
  if [ "$FORCE_DOCKER" = "1" ]; then mode="docker"; fi
  say "Construyendo 6 imágenes (tarda varios minutos) con etiqueta $TAG ..."
  for s in $SERVICES; do
    dir=$(dir_of "$s")
    [ -d "$dir" ] || die "No existe la carpeta de $s"
    echo "   -> $s ($dir)"
    if [ "$mode" = "tasks" ]; then
      log=$(mktemp)
      az acr build --registry "$ACR" --image "$s:$TAG" --image "$s:latest" "$dir" --only-show-errors 2>&1 | tee "$log" | tail -3
      rc=$(grep -c "TasksOperationsNotAllowed" "$log" || true)
      if [ "$rc" -gt 0 ]; then
        echo "   ACR Tasks está bloqueado en suscripciones de estudiante -> se usará Docker local."
        mode="docker"
      elif az acr repository show-tags -n "$ACR" --repository "$s" -o tsv 2>/dev/null | tr -d '\r' | grep -qx "$TAG"; then
        rm -f "$log"; continue
      else
        tail -15 "$log"; die "Falló la compilación de $s en ACR."
      fi
      rm -f "$log"
    fi
    docker_build_push "$s" "$dir"
  done
}

# ------------------------------------------------------------------------- apps
fqdn() { q containerapp show -n "$1" -g "$RG" --query properties.configuration.ingress.fqdn; }

create_app() { # nombre puerto ingress cpu mem [args extra de az]
  local name=$1 port=$2 ing=$3 cpu=$4 mem=$5; shift 5
  if az containerapp show -n "$name" -g "$RG" -o none 2>/dev/null; then
    echo "   (ya existe) actualizando imagen de $name"
    az containerapp update -n "$name" -g "$RG" --image "$ACR_LOGIN/$name:$TAG" --min-replicas "$MIN_REPLICAS" -o none
  else
    echo "   creando $name ($ing, $cpu vCPU / $mem)"
    az containerapp create -n "$name" -g "$RG" --environment "$ENV_NAME" \
      --image "$ACR_LOGIN/$name:$TAG" \
      --registry-server "$ACR_LOGIN" --registry-username "$ACR" --registry-password "$ACR_PASS" \
      --target-port "$port" --ingress "$ing" --cpu "$cpu" --memory "$mem" \
      --min-replicas "$MIN_REPLICAS" --max-replicas 2 "$@" -o none
  fi
}

deploy_apps() {
  [ -n "$TAG" ] || TAG="${LAST_TAG:-latest}"
  ACR_LOGIN=$(q acr show -n "$ACR" -g "$RG" --query loginServer)
  ACR_PASS=$(q acr credential show -n "$ACR" --query "passwords[0].value")
  STG_CONN=$(q storage account show-connection-string -n "$STG" -g "$RG" --query connectionString)
  local PG_HOST="${PG_NAME}.postgres.database.azure.com"
  local REDIS_HOST REDIS_KEY
  REDIS_HOST=$(q redisenterprise show --cluster-name "$REDIS" -g "$RG" --query hostName)
  REDIS_KEY=$(q redisenterprise database list-keys --cluster-name "$REDIS" -g "$RG" --query primaryKey)
  [ -n "$REDIS_KEY" ] || REDIS_KEY=$(q redisenterprise database list-keys --cluster-name "$REDIS" -g "$RG" --name default --query primaryKey)
  [ -n "$REDIS_HOST" ] || die "No se pudo leer el host de Redis."

  say "Desplegando microservicios internos (ingress privado)..."
  create_app auth-service 8084 internal 0.25 0.5Gi \
    --secrets "db-password=$DB_PASS" "jwt-secret=$JWT_SECRET" \
    --env-vars "SERVER_PORT=8084" "DB_HOST=$PG_HOST" "DB_PORT=5432" "DB_NAME=auth_db" \
      "DB_USERNAME=$DB_ADMIN_USER" "DB_PASSWORD=secretref:db-password" "JWT_SECRET=secretref:jwt-secret"

  create_app students-service 8081 internal 0.5 1.0Gi \
    --secrets "db-password=$DB_PASS" "storage-conn=$STG_CONN" \
    --env-vars "SERVER_PORT=8081" "DB_HOST=$PG_HOST" "DB_PORT=5432" "DB_NAME=students_db" \
      "DB_USERNAME=$DB_ADMIN_USER" "DB_PASSWORD=secretref:db-password" \
      "AZURE_STORAGE_CONNECTION_STRING=secretref:storage-conn" "AZURE_STORAGE_CONTAINER_NAME=academic-files" \
      "SEED_ENABLED=true"

  create_app subjects-service 8082 internal 0.5 1.0Gi \
    --secrets "db-password=$DB_PASS" "storage-conn=$STG_CONN" \
    --env-vars "SERVER_PORT=8082" "DB_HOST=$PG_HOST" "DB_PORT=5432" "DB_NAME=subjects_db" \
      "DB_USERNAME=$DB_ADMIN_USER" "DB_PASSWORD=secretref:db-password" \
      "AZURE_STORAGE_CONNECTION_STRING=secretref:storage-conn" "AZURE_STORAGE_CONTAINER_NAME=academic-files" \
      "SEED_ENABLED=true"

  local STUDENTS_FQDN SUBJECTS_FQDN AUTH_FQDN ENROLL_FQDN
  STUDENTS_FQDN=$(fqdn students-service); SUBJECTS_FQDN=$(fqdn subjects-service); AUTH_FQDN=$(fqdn auth-service)

  create_app enrollments-service 8083 internal 0.5 1.0Gi \
    --secrets "db-password=$DB_PASS" \
    --env-vars "SERVER_PORT=8083" "DB_HOST=$PG_HOST" "DB_PORT=5432" "DB_NAME=enrollments_db" \
      "DB_USERNAME=$DB_ADMIN_USER" "DB_PASSWORD=secretref:db-password" \
      "STUDENTS_SERVICE_URL=https://$STUDENTS_FQDN" "SUBJECTS_SERVICE_URL=https://$SUBJECTS_FQDN"
  ENROLL_FQDN=$(fqdn enrollments-service)

  say "Desplegando API Gateway (público, HTTPS)..."
  create_app api-gateway 8080 external 0.5 1.0Gi \
    --secrets "jwt-secret=$JWT_SECRET" "redis-key=$REDIS_KEY" \
    --env-vars "SERVER_PORT=8080" \
      "AUTH_SERVICE_URL=https://$AUTH_FQDN" "STUDENTS_SERVICE_URL=https://$STUDENTS_FQDN" \
      "SUBJECTS_SERVICE_URL=https://$SUBJECTS_FQDN" "ENROLLMENTS_SERVICE_URL=https://$ENROLL_FQDN" \
      "REDIS_HOST=$REDIS_HOST" "REDIS_PORT=10000" "REDIS_PASSWORD=secretref:redis-key" "REDIS_SSL=true" \
      "JWT_SECRET=secretref:jwt-secret" "GATEWAY_SECURITY_ENABLED=true" \
      "GATEWAY_CACHE_ENABLED=true" "GATEWAY_CACHE_TTL_SECONDS=180"

  say "Desplegando Frontend (público, HTTPS)..."
  # El frontend detecta solo el gateway: reemplaza 'frontend.' por 'api-gateway.' en su propio dominio.
  # Por eso las apps DEBEN llamarse exactamente 'frontend' y 'api-gateway' en el mismo entorno.
  create_app frontend 80 external 0.25 0.5Gi
}

# ---------------------------------------------------------------------- resumen
summary() {
  local GW FE i code
  GW="https://$(fqdn api-gateway)"; FE="https://$(fqdn frontend)"
  echo; echo "Esperando a que el gateway responda (el arranque de Java tarda 1-3 min)..."
  for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18; do
    code=$(curl -s -o /dev/null -w "%{http_code}" "$GW/actuator/health" 2>/dev/null || echo 000)
    [ "$code" = "200" ] && break
    sleep 10
  done
  echo "=========================================================================="
  echo "🌐 Frontend:      $FE"
  echo "🚪 Gateway:       $GW"
  echo "🩺 Health:        $GW/actuator/health   (HTTP $code)"
  echo "📖 Swagger:       $GW/swagger-ui.html"
  echo "📍 Región:        $LOCATION   | Grupo de recursos: $RG"
  echo "🔑 Usuarios:      admin@uptc.edu.co / Admin123*   |   estudiante1@uptc.edu.co / Student123*"
  echo "💾 Secretos generados guardados en $STATE_FILE (NO lo subas a Git)"
  echo "💸 Para dejar de gastar crédito:  bash $0 delete"
  echo "=========================================================================="
}

need_state() {
  [ -n "$SUFFIX" ] && [ -n "$LOCATION" ] && [ -n "$PG_NAME" ] || die "No hay despliegue previo en $STATE_FILE. Ejecuta primero: bash $0 all"
}

case "${1:-help}" in
  check)
    preflight; load_state; compute_regions ;;
  all)
    preflight; load_state; init_secrets; compute_regions; infra; build_images; deploy_apps; summary ;;
  images)
    preflight; load_state; need_state; init_secrets; build_images; deploy_apps; summary ;;
  status)
    preflight; load_state; need_state; summary ;;
  delete)
    preflight
    echo "Se borrará TODO el grupo de recursos '$RG' (BD, Redis, Storage, apps)."
    printf "Escribe BORRAR para confirmar: "; read -r ans
    [ "$ans" = "BORRAR" ] || die "Cancelado."
    az group delete -n "$RG" --yes --no-wait
    rm -f "$STATE_FILE"
    echo "Borrado en curso (tarda unos minutos)." ;;
  *)
    sed -n '2,19p' "$0" ;;
esac
