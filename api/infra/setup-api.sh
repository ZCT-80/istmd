#!/usr/bin/env bash
# API için Google Cloud'da bir kez yapılacak kurulum. Cloud Shell'de, proje sahibi
# hesabıyla çalıştırın: bash setup-api.sh
# Tekrar çalıştırılabilir; var olan kaynakları atlar.
set -euo pipefail

PROJECT_ID=bap-tmd
REGION=europe-west3
DB_IP=10.156.0.2
SUBNET_RANGE=10.10.0.0/26   # Cloud Run'a ayrılan adresler; default ağda boş olmalı
MIGRATOR="github-migrator@$PROJECT_ID.iam.gserviceaccount.com"

sa() { echo "$1@$PROJECT_ID.iam.gserviceaccount.com"; }
exists() { "$@" >/dev/null 2>&1; }

gcloud config set project "$PROJECT_ID"

echo "== Servisler"
gcloud services enable run.googleapis.com artifactregistry.googleapis.com \
  secretmanager.googleapis.com compute.googleapis.com apigateway.googleapis.com \
  servicemanagement.googleapis.com servicecontrol.googleapis.com

echo "== Servis hesapları"
for name in api-runtime api-gateway api-deployer; do
  exists gcloud iam service-accounts describe "$(sa $name)" ||
    gcloud iam service-accounts create "$name"
done

echo "== Image deposu"
exists gcloud artifacts repositories describe api --location "$REGION" ||
  gcloud artifacts repositories create api --location "$REGION" --repository-format docker

echo "== Ağ: Cloud Run -> veritabanı"
exists gcloud compute networks subnets describe api-run --region "$REGION" ||
  gcloud compute networks subnets create api-run --network default \
    --region "$REGION" --range "$SUBNET_RANGE"
exists gcloud compute firewall-rules describe allow-api-run-postgres ||
  gcloud compute firewall-rules create allow-api-run-postgres --network default \
    --direction INGRESS --allow tcp:5432 \
    --source-ranges "$SUBNET_RANGE" --destination-ranges "$DB_IP/32"

echo "== Veritabanı şifresi"
if ! exists gcloud secrets describe api-db-password; then
  read -rsp "reader kullanıcısının veritabanı şifresi: " DB_PASSWORD; echo
  [ -n "$DB_PASSWORD" ] || { echo "Şifre boş olamaz." >&2; exit 1; }
  printf %s "$DB_PASSWORD" | gcloud secrets create api-db-password --data-file=-
fi

echo "== Yetkiler"
gcloud secrets add-iam-policy-binding api-db-password --quiet >/dev/null \
  --member "serviceAccount:$(sa api-runtime)" --role roles/secretmanager.secretAccessor
gcloud artifacts repositories add-iam-policy-binding api --location "$REGION" --quiet >/dev/null \
  --member "serviceAccount:$(sa api-deployer)" --role roles/artifactregistry.writer
for name in api-runtime api-gateway; do
  gcloud iam service-accounts add-iam-policy-binding "$(sa $name)" --quiet >/dev/null \
    --member "serviceAccount:$(sa api-deployer)" --role roles/iam.serviceAccountUser
done
for role in roles/run.developer roles/apigateway.admin roles/servicemanagement.configEditor; do
  gcloud projects add-iam-policy-binding "$PROJECT_ID" --condition None --quiet >/dev/null \
    --member "serviceAccount:$(sa api-deployer)" --role "$role"
done
gcloud projects add-iam-policy-binding "$PROJECT_ID" --condition None --quiet >/dev/null \
  --member "serviceAccount:$(sa api-gateway)" --role roles/run.invoker

echo "== GitHub girişi (github-migrator ile aynı repo izni)"
MEMBERS=$(gcloud iam service-accounts get-iam-policy "$MIGRATOR" \
  --flatten 'bindings[].members' \
  --filter 'bindings.role=roles/iam.workloadIdentityUser' \
  --format 'value(bindings.members)')
[ -n "$MEMBERS" ] || { echo "$MIGRATOR üzerinde GitHub izni bulunamadı." >&2; exit 1; }
while read -r member; do
  gcloud iam service-accounts add-iam-policy-binding "$(sa api-deployer)" --quiet >/dev/null \
    --member "$member" --role roles/iam.workloadIdentityUser
  echo "$member"
done <<< "$MEMBERS"

echo "== API Gateway"
exists gcloud api-gateway apis describe istmd-api ||
  gcloud api-gateway apis create istmd-api

echo
echo "Kurulum tamam. GitHub'daki GCP_WIF_PROVIDER değişkeni için sağlayıcı adı:"
for pool in $(gcloud iam workload-identity-pools list --location global --format 'value(name)'); do
  gcloud iam workload-identity-pools providers list --location global \
    --workload-identity-pool "${pool##*/}" --format 'value(name)'
done
