#!/usr/bin/env bash
# Writes a keyless GCP credential file from the Bitbucket step's OIDC token; usage: bitbucket-gcp-credentials.sh <output-path>
set -euo pipefail
OUT=${1:?output path}
: "${BITBUCKET_STEP_OIDC_TOKEN:?enable oidc: true on the step}"
: "${GCP_WIF_PROVIDER_BITBUCKET:?set the repository variable}"
: "${GCP_DEPLOYER_SA:?set the repository variable}"

TOKEN_FILE="$(dirname "$OUT")/bitbucket-oidc-token"
printf '%s' "$BITBUCKET_STEP_OIDC_TOKEN" > "$TOKEN_FILE"
chmod 600 "$TOKEN_FILE"

cat > "$OUT" <<EOF
{
  "type": "external_account",
  "audience": "//iam.googleapis.com/${GCP_WIF_PROVIDER_BITBUCKET}",
  "subject_token_type": "urn:ietf:params:oauth:token-type:jwt",
  "token_url": "https://sts.googleapis.com/v1/token",
  "service_account_impersonation_url": "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/${GCP_DEPLOYER_SA}:generateAccessToken",
  "credential_source": { "file": "${TOKEN_FILE}" }
}
EOF
chmod 600 "$OUT"
echo "GCP credential config written to $OUT"
