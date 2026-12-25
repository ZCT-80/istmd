#!/usr/bin/env bash
# api/openapi.yaml'ı API Gateway'e uygular. GitHub Actions tarafından çağrılır.
set -euo pipefail
: "${PROJECT_ID:?}" "${REGION:?}" "${GATEWAY_REGION:?}" "${SERVICE:?}" "${API_ID:?}" "${GATEWAY_ID:?}"

BACKEND_URL=$(gcloud run services describe "$SERVICE" --region "$REGION" --format 'value(status.url)')
SPEC=$(mktemp -d)/openapi.yaml
sed "s|BACKEND_URL|$BACKEND_URL|" api/openapi.yaml > "$SPEC"

# Config'ler değiştirilemez. Adı içeriğin özetinden türetmek, tanım değişmediğinde
# yeni config oluşturulmasını önler.
CONFIG="cfg-$(sha256sum "$SPEC" | cut -c1-12)"

# API Gateway "name~" filtresini kabul etmiyor; liste alınıp burada süzülür.
CONFIGS=$(gcloud api-gateway api-configs list --api "$API_ID" \
  --format 'value(name.basename(),state)')
STATE=$(awk -v id="$CONFIG" '$1 == id { print $2 }' <<< "$CONFIGS")
if [ "$STATE" != ACTIVE ]; then
  if [ -n "$STATE" ]; then
    gcloud api-gateway api-configs delete "$CONFIG" --api "$API_ID" --quiet
  fi
  gcloud api-gateway api-configs create "$CONFIG" --api "$API_ID" \
    --openapi-spec "$SPEC" \
    --backend-auth-service-account "api-gateway@$PROJECT_ID.iam.gserviceaccount.com"
fi

GATEWAYS=$(gcloud api-gateway gateways list --location "$GATEWAY_REGION" \
  --format 'value(name.basename(),apiConfig.basename())')
CURRENT=$(awk -v id="$GATEWAY_ID" '$1 == id { print $2 }' <<< "$GATEWAYS")
if [ -z "$CURRENT" ]; then
  ACTION=create
elif [ "$CURRENT" != "$CONFIG" ]; then
  ACTION=update
else
  echo "Gateway zaten güncel: $CONFIG"
  exit 0
fi
gcloud api-gateway gateways "$ACTION" "$GATEWAY_ID" --location "$GATEWAY_REGION" \
  --api "$API_ID" --api-config "$CONFIG"
