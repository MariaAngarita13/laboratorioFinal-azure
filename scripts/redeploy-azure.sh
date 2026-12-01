#!/bin/bash
# ==============================================================================
# Re-despliegue en Azure (Cloud Shell, Bash) de un sistema YA creado con deploy-azure.sh:
#   1) reconstruye las 6 imágenes con una etiqueta NUEVA (deploy-azure.sh se salta las que ya existen)
#   2) actualiza cada Container App a esa etiqueta, con 1 réplica mínima (sin arranque en frío)
#   3) enlaza Inscripciones con Estudiantes y Materias (validación B1) y le da más CPU/memoria
#   4) crea el contenedor PRIVADO "logs-datalake", la retención de 30 días solo para datos reales
#      (prefijo year=) y un SAS de solo lectura para quien analiza
# Uso (desde la carpeta Laboratorio4-master):  bash scripts/redeploy-azure.sh
# ==============================================================================
set -euo pipefail
RESOURCE_GROUP="${RESOURCE_GROUP:-rg-distribuidos-lab4-prod}"
CONTAINER_APP_ENV="${CONTAINER_APP_ENV:-cae-distribuidos-lab4}"
ACR_NAME=$(az acr list -g "$RESOURCE_GROUP" --query "[0].name" -o tsv)
[ -n "$ACR_NAME" ] || { echo "No hay ACR en $RESOURCE_GROUP: ejecute primero scripts/deploy-azure.sh"; exit 1; }
STORAGE_NAME="stgdislab4${ACR_NAME#acrdislab4}"
ACR_LOGIN=$(az acr show -n "$ACR_NAME" --query loginServer -o tsv)
TAG=$(date +%Y%m%d%H%M%S)
HEAVY_CPU="${HEAVY_CPU:-0.5}"; HEAVY_MEM="${HEAVY_MEM:-1.0Gi}"
echo "Grupo: $RESOURCE_GROUP | ACR: $ACR_NAME | Storage: $STORAGE_NAME | etiqueta: $TAG"

echo "🔨 Paso 1/4: construyendo imágenes (ACR Tasks, tarda varios minutos)..."
for s in auth-service students-service subjects-service enrollments-service api-gateway frontend; do
  dir="./${s}-main"; [ -d "$dir" ] || dir="./${s}"
  [ -d "$dir" ] || { echo "No existe la carpeta de $s"; exit 1; }
  echo "  -> $s ($dir)"
  az acr build --registry "$ACR_NAME" --image "$s:$TAG" --image "$s:latest" "$dir" --only-show-errors -o none
done

fqdn() { az containerapp show -n "$1" -g "$RESOURCE_GROUP" --query properties.configuration.ingress.fqdn -o tsv; }
upd() { az containerapp update -n "$1" -g "$RESOURCE_GROUP" --image "$ACR_LOGIN/$1:$TAG" --min-replicas 1 "${@:2}" --only-show-errors -o none; }

echo "🚀 Paso 2/4: actualizando Container Apps..."
upd auth-service
upd students-service --cpu "$HEAVY_CPU" --memory "$HEAVY_MEM"
upd subjects-service --cpu "$HEAVY_CPU" --memory "$HEAVY_MEM"
upd enrollments-service --cpu "$HEAVY_CPU" --memory "$HEAVY_MEM" \
  --set-env-vars "STUDENTS_SERVICE_URL=https://$(fqdn students-service)" "SUBJECTS_SERVICE_URL=https://$(fqdn subjects-service)"
upd api-gateway
upd frontend

echo "🪣 Paso 3/4: bucket privado logs-datalake y retención..."
CONN=$(az storage account show-connection-string -n "$STORAGE_NAME" -g "$RESOURCE_GROUP" --query connectionString -o tsv)
az storage container create --name logs-datalake --account-name "$STORAGE_NAME" --connection-string "$CONN" --public-access off -o none
cat > /tmp/retencion.json <<JSON
{"rules":[{"enabled":true,"name":"retencion-datos-reales-30d","type":"Lifecycle",
 "definition":{"actions":{"baseBlob":{"delete":{"daysAfterModificationGreaterThan":30}}},
 "filters":{"blobTypes":["blockBlob"],"prefixMatch":["logs-datalake/year="]}}}]}
JSON
az storage account management-policy create --account-name "$STORAGE_NAME" -g "$RESOURCE_GROUP" --policy @/tmp/retencion.json -o none
EXP=$(date -u -d "+30 days" '+%Y-%m-%dT%H:%MZ')
READ_SAS=$(az storage container generate-sas --account-name "$STORAGE_NAME" --name logs-datalake --permissions rl --expiry "$EXP" --connection-string "$CONN" -o tsv)

GW="https://$(fqdn api-gateway)"
echo "=========================================================================="
echo "🎉 Re-despliegue completado (etiqueta $TAG)"
echo "🚪 Gateway:  $GW   (salud: $GW/actuator/health)"
echo "💻 Frontend: https://$(fqdn frontend)"
echo "🪣 Storage:  $STORAGE_NAME / logs-datalake (privado; datos reales se borran a los 30 días, 'simulado/' no)"
echo "👁  SAS de SOLO LECTURA para quien analiza (vence $EXP):"
echo "    $READ_SAS"
echo "Siguiente: exportar logs y subir al bucket (ver guía). Credencial de escritura del recolector:"
echo "    export AZURE_STORAGE_CONNECTION_STRING=\$(az storage account show-connection-string -n $STORAGE_NAME -g $RESOURCE_GROUP --query connectionString -o tsv)"
echo "=========================================================================="
