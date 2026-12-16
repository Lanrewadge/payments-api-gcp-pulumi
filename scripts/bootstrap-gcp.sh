#!/usr/bin/env bash
# One-time GCP setup: deployer SA + Workload Identity Federation for GitHub Actions (and Bitbucket if BITBUCKET_* are set); usage: bootstrap-gcp.sh <project-id> <owner/repo>
set -euo pipefail

PROJECT_ID=${1:?gcp project id}
GITHUB_REPO=${2:?github owner/repo}
SA_NAME=github-deployer
POOL=github
PROVIDER=github-oidc
SA_EMAIL="${SA_NAME}@${PROJECT_ID}.iam.gserviceaccount.com"
PROJECT_NUMBER=$(gcloud projects describe "$PROJECT_ID" --format='value(projectNumber)')

echo "Enabling bootstrap APIs"
gcloud services enable iam.googleapis.com iamcredentials.googleapis.com sts.googleapis.com \
  cloudresourcemanager.googleapis.com serviceusage.googleapis.com --project "$PROJECT_ID"

echo "Creating deployer service account"
gcloud iam service-accounts describe "$SA_EMAIL" --project "$PROJECT_ID" > /dev/null 2>&1 ||
  gcloud iam service-accounts create "$SA_NAME" --project "$PROJECT_ID" --display-name "GitHub Actions deployer"

# Roles Pulumi needs to manage this stack; projectIamAdmin is required to grant roles/cloudsql.client
for role in roles/run.admin roles/cloudsql.admin roles/artifactregistry.admin roles/secretmanager.admin \
  roles/iam.serviceAccountAdmin roles/iam.serviceAccountUser roles/resourcemanager.projectIamAdmin \
  roles/serviceusage.serviceUsageAdmin; do
  gcloud projects add-iam-policy-binding "$PROJECT_ID" --member "serviceAccount:${SA_EMAIL}" \
    --role "$role" --condition None --quiet > /dev/null
  echo "  granted $role"
done

echo "Creating Workload Identity pool and GitHub OIDC provider"
gcloud iam workload-identity-pools describe "$POOL" --project "$PROJECT_ID" --location global > /dev/null 2>&1 ||
  gcloud iam workload-identity-pools create "$POOL" --project "$PROJECT_ID" --location global --display-name "GitHub Actions"
gcloud iam workload-identity-pools providers describe "$PROVIDER" --project "$PROJECT_ID" --location global \
  --workload-identity-pool "$POOL" > /dev/null 2>&1 ||
  gcloud iam workload-identity-pools providers create-oidc "$PROVIDER" --project "$PROJECT_ID" --location global \
    --workload-identity-pool "$POOL" --display-name "GitHub OIDC" \
    --issuer-uri "https://token.actions.githubusercontent.com" \
    --attribute-mapping "google.subject=assertion.sub,attribute.repository=assertion.repository" \
    --attribute-condition "assertion.repository == '${GITHUB_REPO}'"

# Only workflows in this exact repository can impersonate the deployer
MEMBER="principalSet://iam.googleapis.com/projects/${PROJECT_NUMBER}/locations/global/workloadIdentityPools/${POOL}/attribute.repository/${GITHUB_REPO}"
for role in roles/iam.workloadIdentityUser roles/iam.serviceAccountOpenIdTokenCreator; do
  gcloud iam service-accounts add-iam-policy-binding "$SA_EMAIL" --project "$PROJECT_ID" \
    --role "$role" --member "$MEMBER" --condition None --quiet > /dev/null
done

# Optional Bitbucket Pipelines trust: set BITBUCKET_WORKSPACE, BITBUCKET_WORKSPACE_UUID and BITBUCKET_REPO_UUID (UUIDs without braces)
if [[ -n "${BITBUCKET_WORKSPACE:-}" ]]; then
  : "${BITBUCKET_WORKSPACE_UUID:?}" "${BITBUCKET_REPO_UUID:?}"
  BB_POOL=bitbucket
  BB_PROVIDER=bitbucket-oidc
  echo "Creating Workload Identity pool and Bitbucket OIDC provider"
  gcloud iam workload-identity-pools describe "$BB_POOL" --project "$PROJECT_ID" --location global > /dev/null 2>&1 ||
    gcloud iam workload-identity-pools create "$BB_POOL" --project "$PROJECT_ID" --location global --display-name "Bitbucket Pipelines"
  gcloud iam workload-identity-pools providers describe "$BB_PROVIDER" --project "$PROJECT_ID" --location global \
    --workload-identity-pool "$BB_POOL" > /dev/null 2>&1 ||
    gcloud iam workload-identity-pools providers create-oidc "$BB_PROVIDER" --project "$PROJECT_ID" --location global \
      --workload-identity-pool "$BB_POOL" --display-name "Bitbucket OIDC" \
      --issuer-uri "https://api.bitbucket.org/2.0/workspaces/${BITBUCKET_WORKSPACE}/pipelines-config/identity/oidc" \
      --allowed-audiences "ari:cloud:bitbucket::workspace/${BITBUCKET_WORKSPACE_UUID}" \
      --attribute-mapping "google.subject=assertion.sub,attribute.repository_uuid=assertion.repositoryUuid" \
      --attribute-condition "assertion.repositoryUuid == '{${BITBUCKET_REPO_UUID}}'"
  # The provider condition already limits this pool to one repository
  BB_MEMBER="principalSet://iam.googleapis.com/projects/${PROJECT_NUMBER}/locations/global/workloadIdentityPools/${BB_POOL}/*"
  gcloud iam service-accounts add-iam-policy-binding "$SA_EMAIL" --project "$PROJECT_ID" \
    --role roles/iam.workloadIdentityUser --member "$BB_MEMBER" --condition None --quiet > /dev/null
  echo "Bitbucket repository variable: GCP_WIF_PROVIDER_BITBUCKET = projects/${PROJECT_NUMBER}/locations/global/workloadIdentityPools/${BB_POOL}/providers/${BB_PROVIDER}"
fi

cat <<EOF

Done. Add these to GitHub -> Settings -> Secrets and variables -> Actions:

  Variables
    GCP_PROJECT_ID     ${PROJECT_ID}
    GCP_REGION         europe-west1
    GCP_WIF_PROVIDER   projects/${PROJECT_NUMBER}/locations/global/workloadIdentityPools/${POOL}/providers/${PROVIDER}
    GCP_DEPLOYER_SA    ${SA_EMAIL}

  Secret
    PULUMI_ACCESS_TOKEN   (create one at app.pulumi.com -> Personal access tokens)
EOF
