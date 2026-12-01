# s3

This group creates one acquisition bucket per environment, named
`address-lookup-<environment>-acquisition`. The bucket holds two prefixes:

| Prefix | Contents |
| --- | --- |
| `control/` | Plans, cursors and receipts. Not scanned by GuardDuty. |
| `landing/` | Downloads and manifests. Scanned by GuardDuty (ALS-104). |

Prefixes are object keys, not directories. No empty folder objects are created.

## Inputs

| Variable | Type | Default | Description |
| --- | --- | --- | --- |
| `aws_profile` | `string` | Required | AWS profile. Selects the default KMS alias and the access-log account. |
| `environment` | `string` | Required | Environment name, such as `cidev`. |
| `aws_region` | `string` | `eu-west-2` | AWS region. |
| `kms_key_id` | `string` | `null` | Customer-managed key ARN, ID or alias. `null` selects `alias/<aws_profile>/environment-services-kms`. |
| `landing_retention_days` | `number` | `30` | Days before Landing objects tagged `retention=download` expire. |
| `noncurrent_retention_days` | `number` | `30` | Days before noncurrent versions of those objects expire. |
| `audit_retention_days` | `number` | `365` | Days before noncurrent Control versions expire. |
| `reconciliation_lambda_arns` | `map(string)` | `{}` | Deployed Lambda ARNs keyed by `extraction` or `import`. Each gets a reconciliation schedule. |
| `reconciliation_schedule` | `string` | `rate(5 minutes)` | EventBridge schedule expression for reconciliation. |

## Outputs

| Output | Description |
| --- | --- |
| `source_bucket` | Bucket name. Set `CONTROL_BUCKET` and `LANDING_BUCKET` to this value. |
| `acquisition_prefixes` | The `control/` and `landing/` prefixes. |
| `kms_key_arn` | The KMS key used for bucket encryption. |
| `guardduty_malware_protection_plan_id` | The GuardDuty Malware Protection plan for `landing/`. |
| `guardduty_role_arn` | The IAM role GuardDuty assumes to scan and tag objects. |

## Bucket settings

- Versioning is enabled. Extraction and Upload pin to the object `versionId`.
- SSE-KMS with the customer-managed key, with an S3 Bucket Key.
- Block Public Access and `BucketOwnerEnforced` ownership.
- The bucket policy denies requests that do not use TLS.
- Server access logs go to the existing
  `<account>-<region>-s3-access-logs.ch.gov.uk` bucket, through the shared
  `s3_access_logging` module.
- `prevent_destroy` protects the bucket.

The key policy of the existing key allows the account root only, so IAM
policies grant key use. This group does not write a key policy.

## Lifecycle

| Prefix | Rule |
| --- | --- |
| `landing/` tagged `retention=download` | Expire after `landing_retention_days`. Expire noncurrent versions after `noncurrent_retention_days`. |
| `landing/` | Abort incomplete multipart uploads after 1 day. Remove expired delete markers. |
| `control/` | Keep current objects. Expire noncurrent versions after `audit_retention_days`. Abort incomplete multipart uploads after 7 days. |

Manifests and archives are not tagged, so they do not expire. Download must add
the `retention=download` tag; until it does, Landing objects do not expire.

The retention periods are placeholders. Agree them before staging and live.

## Malware scanning

A GuardDuty Malware Protection plan scans new objects under `landing/` only.
`control/` is not scanned.

- Tagging is enabled. GuardDuty adds a `GuardDutyMalwareScanStatus` tag to each
  scanned object. Downstream Lambdas read the tag before they use an object.
- GuardDuty assumes the `address-lookup-<environment>-guardduty-malware-scan`
  role. The role can manage the GuardDuty EventBridge rule, enable bucket
  notifications, read and tag `landing/` objects, and use the bucket key
  through S3.
- `prevent_destroy` protects the plan, the role and its policy.

GuardDuty Malware Protection for S3 must be available in the account. One plan
is allowed per bucket.

## Reconciliation

For each entry in `reconciliation_lambda_arns`, this group creates an
EventBridge rule on `reconciliation_schedule` that invokes the Lambda. The
Lambda resumes from its cursor in `control/` and processes any `landing/`
manifests it has not yet handled, for example after a missed scan event.
Leave the map empty until the Lambdas are deployed. For example:

```hcl
reconciliation_lambda_arns = {
  extraction = "arn:aws:lambda:eu-west-2:<account>:function:<extraction>"
  import     = "arn:aws:lambda:eu-west-2:<account>:function:<import>"
}
```

## Database import

This group associates an `s3Import` IAM role with the existing
`<environment>-address-rds` Aurora cluster. The role can read `landing/` and
decrypt with the bucket key. Apply the Aurora group first.

The Aurora group allows HTTPS egress to S3 and the `aws_s3` and `aws_commons`
extensions. This group does not install the extensions or grant database roles.
To verify the import in cidev, connect as the master user, upload a small test
object to `landing/`, then run:

```sql
CREATE EXTENSION IF NOT EXISTS aws_s3 CASCADE;
CREATE TEMPORARY TABLE s3_import_check (line text);
SELECT aws_s3.table_import_from_s3(
    's3_import_check', '', '(format text)',
    aws_commons.create_s3_uri('<source_bucket>', 'landing/<test object>', 'eu-west-2'));
SELECT * FROM s3_import_check;
```

## Deployment

Apply with the `<env>-s3-plan` and `<env>-s3-apply` Concourse jobs.

For a local plan, use approved AWS credentials and the environment's backend
configuration:

```sh
export AWS_PROFILE=development-eu-west-2
terraform -chdir=terraform/groups/s3 init \
  -backend-config=/path/to/cidev-backend.hcl
terraform -chdir=terraform/groups/s3 plan \
  -var-file=profiles/development-eu-west-2/cidev/vars
```
