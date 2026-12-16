import * as pulumi from "@pulumi/pulumi";
import * as gcp from "@pulumi/gcp";
import * as random from "@pulumi/random";
import * as dockerBuild from "@pulumi/docker-build";

const gcpConfig = new pulumi.Config("gcp");
const project = gcpConfig.require("project");
const region = gcpConfig.require("region");

const config = new pulumi.Config();
const name = config.get("serviceName") ?? "ledger-api";
const dbTier = config.get("dbTier") ?? "db-f1-micro";
const deletionProtection = config.getBoolean("deletionProtection") ?? false;
const allowUnauthenticated = config.getBoolean("allowUnauthenticated") ?? false;
// CI sets this to the commit SHA: pulumi config set imageTag $COMMIT_SHA
const imageTag = config.get("imageTag") ?? "latest";

// APIs the stack needs; left enabled on destroy so other workloads are not affected
const apis = [
  "run.googleapis.com",
  "sqladmin.googleapis.com",
  "artifactregistry.googleapis.com",
  "secretmanager.googleapis.com",
].map((service) => new gcp.projects.Service(service.split(".")[0], { service, disableOnDestroy: false }));

// Container image: built from ../app and pushed to Artifact Registry
const registry = new gcp.artifactregistry.Repository("images", {
  repositoryId: "ledger-repo",
  location: region,
  format: "DOCKER",
  description: "Container images for the ledger API",
}, { dependsOn: apis });

const registryHost = `${region}-docker.pkg.dev`;
const image = new dockerBuild.Image("api-image", {
  context: { location: "../app" },
  platforms: ["linux/amd64"],
  push: true,
  tags: [pulumi.interpolate`${registryHost}/${project}/${registry.repositoryId}/ledger-api:${imageTag}`],
  registries: [{
    address: registryHost,
    username: "oauth2accesstoken",
    password: gcp.organizations.getClientConfigOutput().accessToken,
  }],
});

// Cloud SQL for PostgreSQL: no authorized networks, so it is only reachable through the Cloud SQL connector
const instance = new gcp.sql.DatabaseInstance("ledger-db", {
  databaseVersion: "POSTGRES_16",
  region,
  deletionProtection,
  settings: {
    tier: dbTier,
    edition: "ENTERPRISE",
    availabilityType: "ZONAL",
    diskType: "PD_SSD",
    diskSize: 10,
    diskAutoresize: true,
    backupConfiguration: { enabled: true, pointInTimeRecoveryEnabled: true },
    ipConfiguration: { ipv4Enabled: true, sslMode: "ENCRYPTED_ONLY" },
    deletionProtectionEnabled: deletionProtection,
  },
}, { dependsOn: apis });

const database = new gcp.sql.Database("ledger", { instance: instance.name, name: "ledger" });

const dbPassword = new random.RandomPassword("db-password", { length: 32, special: false });
const dbUser = new gcp.sql.User("ledger-app", { instance: instance.name, name: "ledger_app", password: dbPassword.result });

const dbPasswordSecret = new gcp.secretmanager.Secret("db-password", {
  secretId: `${name}-db-password`,
  replication: { auto: {} },
}, { dependsOn: apis });
const dbPasswordVersion = new gcp.secretmanager.SecretVersion("db-password", {
  secret: dbPasswordSecret.id,
  secretData: dbPassword.result,
});

// Runtime identity: can connect to Cloud SQL and read only its own DB password
const runtimeSa = new gcp.serviceaccount.Account("runtime-sa", {
  accountId: `${name}-run`,
  displayName: "Ledger API runtime",
});
const runtimeMember = pulumi.interpolate`serviceAccount:${runtimeSa.email}`;
const sqlClient = new gcp.projects.IAMMember("runtime-sql-client", { project, role: "roles/cloudsql.client", member: runtimeMember });
const secretAccess = new gcp.secretmanager.SecretIamMember("runtime-secret-access", {
  secretId: dbPasswordSecret.id,
  role: "roles/secretmanager.secretAccessor",
  member: runtimeMember,
});

// pgjdbc reaches the socket Cloud Run mounts at /cloudsql/<connection-name> through junixsocket
const jdbcUrl = pulumi.interpolate`jdbc:postgresql://localhost/${database.name}?socketFactory=org.newsclub.net.unix.AFUNIXSocketFactory$FactoryArg&socketFactoryArg=/cloudsql/${instance.connectionName}/.s.PGSQL.5432&sslmode=disable`;

const service = new gcp.cloudrunv2.Service("ledger-api", {
  name,
  location: region,
  ingress: "INGRESS_TRAFFIC_ALL",
  deletionProtection: false,
  template: {
    serviceAccount: runtimeSa.email,
    scaling: { minInstanceCount: 0, maxInstanceCount: 3 },
    maxInstanceRequestConcurrency: 40,
    volumes: [{ name: "cloudsql", cloudSqlInstance: { instances: [instance.connectionName] } }],
    containers: [{
      image: image.ref,
      ports: { containerPort: 8080 },
      resources: { limits: { cpu: "1", memory: "1Gi" }, startupCpuBoost: true },
      envs: [
        { name: "SPRING_DATASOURCE_URL", value: jdbcUrl },
        { name: "SPRING_DATASOURCE_USERNAME", value: dbUser.name },
        { name: "SPRING_DATASOURCE_PASSWORD", valueSource: { secretKeyRef: { secret: dbPasswordSecret.secretId, version: dbPasswordVersion.version } } },
      ],
      volumeMounts: [{ name: "cloudsql", mountPath: "/cloudsql" }],
      startupProbe: { httpGet: { path: "/actuator/health/readiness" }, periodSeconds: 5, failureThreshold: 36 },
      livenessProbe: { httpGet: { path: "/actuator/health/liveness" }, periodSeconds: 30 },
    }],
  },
}, { dependsOn: [sqlClient, secretAccess] });

if (allowUnauthenticated) {
  new gcp.cloudrunv2.ServiceIamMember("public-invoker", {
    name: service.name,
    location: region,
    role: "roles/run.invoker",
    member: "allUsers",
  });
}

export const url = service.uri;
export const registryUrl = pulumi.interpolate`${registryHost}/${project}/${registry.repositoryId}`;
export const imageRef = image.ref;
export const instanceConnectionName = instance.connectionName;
export const runtimeServiceAccount = runtimeSa.email;
export const publicAccess = allowUnauthenticated;
