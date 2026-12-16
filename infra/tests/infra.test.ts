import { test, before } from "node:test";
import * as assert from "node:assert/strict";
import * as pulumi from "@pulumi/pulumi";

type Created = { type: string; name: string; inputs: any };
const created: Created[] = [];

before(async () => {
  pulumi.runtime.setAllConfig({ "gcp:project": "test-project", "gcp:region": "europe-west1" });
  await pulumi.runtime.setMocks(
    {
      newResource: (args) => {
        created.push({ type: args.type, name: args.name, inputs: args.inputs });
        return { id: `${args.name}-id`, state: { ...args.inputs, connectionName: "test-project:europe-west1:db", email: `${args.name}@test.iam` } };
      },
      call: (args) => (args.token === "gcp:organizations/getClientConfig:getClientConfig" ? { accessToken: "fake-token", project: "test-project" } : args.inputs),
    },
    "fintech-ledger",
    "test",
    false,
  );
  const stack = require("../index");
  await new Promise((resolve) => stack.url.apply(resolve));
  await new Promise((resolve) => setTimeout(resolve, 200));
});

const ofType = (type: string) => created.filter((r) => r.type === type);
const one = (type: string) => {
  const found = ofType(type);
  assert.equal(found.length, 1, `expected exactly one ${type}`);
  return found[0].inputs;
};

test("Cloud SQL is PostgreSQL 16 with backups, PITR and no authorized networks", () => {
  const db = one("gcp:sql/databaseInstance:DatabaseInstance");
  assert.equal(db.databaseVersion, "POSTGRES_16");
  assert.equal(db.settings.backupConfiguration.enabled, true);
  assert.equal(db.settings.backupConfiguration.pointInTimeRecoveryEnabled, true);
  assert.equal(db.settings.ipConfiguration.sslMode, "ENCRYPTED_ONLY");
  assert.ok(!db.settings.ipConfiguration.authorizedNetworks?.length, "no IP ranges may be allowed directly");
});

test("the database password comes from Secret Manager, never a plain env value", () => {
  const svc = one("gcp:cloudrunv2/service:Service");
  const env = svc.template.containers[0].envs.find((e: any) => e.name === "SPRING_DATASOURCE_PASSWORD");
  assert.ok(env.valueSource.secretKeyRef, "SPRING_DATASOURCE_PASSWORD must use secretKeyRef");
  assert.equal(env.value, undefined);
});

test("Cloud Run connects through the Cloud SQL volume and runs as its own service account", () => {
  const svc = one("gcp:cloudrunv2/service:Service");
  assert.deepEqual(svc.template.volumes[0].cloudSqlInstance.instances, ["test-project:europe-west1:db"]);
  assert.equal(svc.template.serviceAccount, "runtime-sa@test.iam");
});

test("Cloud Run scales to zero, uses the ledger-repo image and the Cloud SQL socket URL", () => {
  const svc = one("gcp:cloudrunv2/service:Service");
  assert.equal(svc.template.scaling.minInstanceCount, 0);
  assert.equal(one("gcp:artifactregistry/repository:Repository").repositoryId, "ledger-repo");
  const url = svc.template.containers[0].envs.find((e: any) => e.name === "SPRING_DATASOURCE_URL").value;
  assert.match(url, /socketFactoryArg=\/cloudsql\/test-project:europe-west1:db\/\.s\.PGSQL\.5432/);
});

test("the API is private by default (no allUsers invoker)", () => {
  assert.equal(ofType("gcp:cloudrunv2/serviceIamMember:ServiceIamMember").length, 0);
});

test("the runtime identity only gets Cloud SQL client and access to its own secret", () => {
  const projectRoles = ofType("gcp:projects/iAMMember:IAMMember").map((r) => r.inputs.role);
  assert.deepEqual(projectRoles, ["roles/cloudsql.client"]);
  const secretRoles = ofType("gcp:secretmanager/secretIamMember:SecretIamMember").map((r) => r.inputs.role);
  assert.deepEqual(secretRoles, ["roles/secretmanager.secretAccessor"]);
});
