# s3

Each environment creates an acquisition bucket in its own AWS account and region,
named `address-lookup-<environment>-acquisition`, distinct from the earlier
`address-lookup-<environment>-landing` names. S3 names are globally unique,
so availability must still be confirmed.
No shared-services bucket is created or modified.

| Environment | Control prefix | Landing prefix |
| --- | --- | --- |
| Development (`cidev`) | `control/` | `landing/` |
| Staging | `control/` | `landing/` |
| Live | `control/` | `landing/` |

Prefixes are S3 object keys, not directories; no empty folder objects are created.
The `source_bucket`, `bucket_names` and `bucket_arns` outputs identify the new
bucket. `acquisition_prefixes` provides the environment's control and landing
paths. The latter two bucket outputs retain the `landing` map key for consumers.

## Inputs

| Variable | Type | Default | Description |
| --- | --- | --- | --- |
| `aws_profile` | `string` | Required | Environment AWS profile; also selects the default KMS alias and logging account name. |
| `environment` | `string` | Required | Environment name used in resource names, such as `cidev`. |
| `aws_region` | `string` | `eu-west-2` | AWS region for the resources. |
| `acquisition_root_prefix` | `string` | `""` | Optional namespace before `control/` and `landing/`, without leading or trailing slashes. |
| `kms_key_id` | `string` | `null` | Existing customer-managed key ARN, ID or alias; `null` selects `alias/<aws_profile>/environment-services-kms`. |
| `landing_retention_days` | `number` | `30` | Days before current Landing objects expire. |
| `noncurrent_retention_days` | `number` | `30` | Days before noncurrent Landing object versions expire. |
| `audit_retention_days` | `number` | `365` | Days before noncurrent Control object versions expire. |

## Bucket settings

The bucket has versioning, Block Public Access, `BucketOwnerEnforced` ownership,
default SSE-KMS and a bucket policy denying non-TLS requests. It uses the existing
customer-managed `alias/<aws_profile>/environment-services-kms` key by default;
set `kms_key_id` to another key ARN, ID or alias if needed. The key must exist
in the account and region, and its policy must permit the relevant roles through
IAM or directly. `kms_key_arn` exposes the selected key.

The shared `s3_access_logging` module sends server access logs to the existing
`<account>-<region>-s3-access-logs.ch.gov.uk` bucket under
`<account-id>/<region>/<source-bucket>/`. The destination must already exist in
the same account and region and permit S3 log delivery. This group does not
create the log destination.

| Prefix | Lifecycle |
| --- | --- |
| `control/` | Retain current plans, cursors and receipts; expire noncurrent versions after `audit_retention_days` (365). |
| `landing/` | Expire all current objects after `landing_retention_days` (30); expire all noncurrent versions after `noncurrent_retention_days` (30); remove expired delete markers. |

Incomplete multipart uploads are aborted after one day under Landing and seven
days under Control. Landing expiry includes manifests and archives and does not
depend on upload tags, so Download does not need `s3:PutObjectTagging` for retention.
Current Control objects are not expired. The retention periods still need agreement.

## Database import

This group associates an `s3Import` IAM role with the existing
`<environment>-address-rds` Aurora cluster. The role can read Landing objects
and decrypt them with the selected bucket key; the key policy must allow this.
Apply the Aurora group first.

The Aurora group permits HTTPS egress to S3 and allows the `aws_s3` and
`aws_commons` extensions. The database subnets still need a route to S3, and any
endpoint policy must permit access to the bucket.

Installing the extensions and granting the role that runs the FULL import are
not automated here: they belong to the FULL database route (Supply Pipeline),
which also decides the importing role. To verify the import in cidev, connect
as the master user using the approved database access method, upload a small
test object to `landing/`, then run:

```sql
CREATE EXTENSION IF NOT EXISTS aws_s3 CASCADE;
CREATE TEMPORARY TABLE s3_import_check (line text);
SELECT aws_s3.table_import_from_s3(
    's3_import_check', '', '(format text)',
    aws_commons.create_s3_uri('<source_bucket>', 'landing/<test object>', 'eu-west-2'));
SELECT * FROM s3_import_check;
```

Retention periods require agreement before deployment; the defaults above are
not an approval.

## Download and GuardDuty

`download_storage_policy_json` grants prefix-scoped listing, reading (including
versions), writing and multipart-upload aborts under the environment's control
and landing prefixes, plus KMS decrypt and data-key permissions through S3.
It does not grant deletion or access to other prefixes. Pass it to the shared
Lambda module's `additional_policies`, following
`terraform/groups/db-migrate/main.tf`; this group does not deploy Download.

GuardDuty is being implemented separately on `feature/als-104-guardduty`.
This group does not configure scan protection. The separate integration must
scan the corresponding landing prefix and exclude control.

## Deployment and state

Terraform 1.3 or later is required. Review each environment's real remote-state
plan before applying; do not assume previously deployed resources or state are
absent. The new bucket is protected by `prevent_destroy`; changing or retiring
it requires an explicit migration decision.

If `aws_s3_bucket.acquisition` already exists with the previous account-ID-based
name, this naming change requires a replacement that `prevent_destroy` will block.
Coordinate a separate bucket and data migration before applying; do not remove
that protection to force a rename. The `moved` block preserves an existing logging
resource when moving it into the shared logging module.

Terraform 1.3 cannot use `removed` blocks. Before applying, inspect each
environment's remote state and, if it contains any of the former bucket resource
addresses below, back up the state and remove those addresses from state using
`terraform state rm` with that environment's backend and workspace selected.
Do not delete the resources themselves. The pipeline rejects plans containing
deletions; do not bypass that check. The affected addresses are:

```
aws_s3_bucket.this
aws_s3_bucket_logging.this
module.access_logging
aws_s3_bucket_versioning.this
aws_s3_bucket_public_access_block.this
aws_s3_bucket_ownership_controls.this
aws_s3_bucket_server_side_encryption_configuration.this
aws_s3_bucket_policy.this
aws_s3_bucket_lifecycle_configuration.landing
aws_s3_bucket_lifecycle_configuration.control
aws_s3_bucket_lifecycle_configuration.quarantine
```

The new resources use distinct Terraform addresses and bucket names; old buckets
and shared-services contents are not moved or deleted. If data exists there,
arrange and verify a separate migration. If GuardDuty resources are already
managed in this group's state, removing their configuration may plan their
destruction; coordinate any state transfer and scanning transition before applying.

Apply with the `<env>-s3-plan` / `<env>-s3-apply` Concourse jobs after confirming
the bucket name, key, logging destination and state transition.

For an equivalent local plan, use approved AWS credentials and the existing
environment's backend configuration; do not initialise a new state:

```sh
export AWS_PROFILE=development-eu-west-2
terraform -chdir=terraform/groups/s3 init \
  -backend-config=/path/to/existing-cidev-backend.hcl
terraform -chdir=terraform/groups/s3 plan \
  -var-file=profiles/development-eu-west-2/cidev/vars
```

The backend file is environment-specific and is not supplied by this group.
Use the reviewed Concourse apply job for deployment.

This is infrastructure preparation only. The profiles use an empty
`acquisition_root_prefix` for the root-level `control/` and `landing/` layout
proposed by ALS-104. The current Lambdas use unprefixed keys and separate bucket
settings; they must be updated before they can use these prefixes. Configure
both `CONTROL_BUCKET` and `LANDING_BUCKET` to the acquisition bucket when
deploying the updated Lambdas. Changing bucket names or prefixes does not
migrate existing objects or state.
