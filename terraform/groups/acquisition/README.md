# acquisition

Deploys the acquisition Lambdas and their IAM roles (ALS-140, ALS-145). The
schedules, the Supply pipeline permissions and the monthly FULL archive
functions are added by the tickets that need them.

A function is created only when its release artefact key is set. Extraction is
released (`extraction_artifact_key` is required). Download and Upload are
placeholders: `download_artifact_key` and `upload_artifact_key` default to
`null`, so their function, role, alarm, network rules and Vault lookup are not
created. Set the key (the `address-lookup-build-lambdas` pipeline will pass it
once the Java code is released) to create them. Upload also needs
`upload_enabled = true` in `terraform/groups/aurora` first.

| Function | Network | Concurrency | Memory / timeout | Reads | Writes |
|---|---|---|---|---|---|
| `address-lookup-ngd-download-<env>` | No VPC (egress to `api.os.uk`) | Reserved 1 | 10240 MB / 1800 s | Its cursor, landing feeds | Its cursor, landing feeds (multipart) |
| `address-lookup-ngd-extraction-<env>` | No VPC | Reserved 1 | 10240 MB, 10240 MB `/tmp` / 1800 s | `initial_full` feed and its tags | `initial_full` feed (unpacked CSVs, `manifest/unpack_state.json`) |
| `address-lookup-ngd-upload-<env>` | Aurora data subnets | Reserved 1 (`upload_reserved_concurrency`) | 4096 MB / 1800 s | Its cursor, `daily_cou` feed and its tags, upload DB credentials | Its cursor, `daily_cou` receipts, PostgreSQL (direct, no RDS Proxy) |

Download and Upload handle both feeds (COU and FULL); the event says which.
Extraction handles the FULL feed only. Async
retries are 0: the next scheduled run resumes from the cursor. Each function
has an `Errors > 0` alarm to `common-services-<env>-cloudwatch-alarms-notify-topic`.

Download and Extraction are plain `aws_lambda_function` resources, as in
`companieshouse/s3-av-scanner`, because `terraform-modules` `aws/lambda` always
attaches a VPC. Upload uses `aws/lambda`, as `terraform/groups/db-migrate` does.

## Contract for the Lambda code

Environment variables:

| Variable | Functions | Value |
|---|---|---|
| `CONTROL_BUCKET`, `LANDING_BUCKET` | all | `address-lookup-<env>-acquisition` (one bucket, `terraform/groups/s3`) |
| `CONTROL_PREFIX` | all | `control/` |
| `LANDING_PREFIX` | all | `landing/` |
| `CURSOR_PREFIX` | all | `<CONTROL_PREFIX>cursors/` |
| `OS_API_KEY` | download | The OS Data Hub API key, from Vault `os_api_key` |
| `FULL_PACKAGE_ID` | extraction | `full_package_id` (the OS Data Hub FULL package ID) |
| `OS_PACKAGES` | extraction | `<full_package_id>=initial_full` |
| `FULL_CONTROL_PREFIX`, `FULL_LANDING_PREFIX` | extraction | `control/`, `landing/` |
| `DB_CREDENTIALS_PARAMETER` | upload | `/address-lookup/<env>/db/upload` (SecureString `{"username","password","jdbcUrl"}`) |
| `AWS_ENDPOINT_URL_SSM` | upload | The aurora group's SSM endpoint (private DNS is off) |

IAM limits each function to:

* its own cursor objects, as in the code's `KeyLayout` (`feature/als-137-folder-layout`):
  Download `CURSOR_PREFIX<package>.json`, Extraction `CURSOR_PREFIX<package>.extraction.json`,
  Upload `CURSOR_PREFIX<package>.upload.json`. Download is explicitly denied the other two.
  `reconciliation/` and `metadata/checksums/` in Control are not granted yet.
* the landing feed prefixes `<LANDING_PREFIX><feed>/*`: Download
  `daily_cou` and `initial_full` (`download_feeds`), Extraction `initial_full`
  (`extraction_feeds`), Upload
  `daily_cou` (`upload_feeds`). Packages, receipts and next-version pointers
  must live under the feed prefix.
* `s3:ListBucket` only with a `prefix` inside `CURSOR_PREFIX` or its feed prefixes.
  Listing the bucket root is denied.
* versioned reads (`s3:GetObjectVersion`, and `s3:GetObjectVersionTagging` for the
  GuardDuty tag check in Extraction and Upload), because the code reads by `versionId`.
* `s3:PutObjectTagging` for Download. It tags each ZIP `retention=download` when it
  creates the upload, so the `terraform/groups/s3` lifecycle rule expires it.

The code must:

* prepend `CONTROL_PREFIX` / `LANDING_PREFIX` to its keys. `terraform/groups/s3` makes one
  bucket, so `CONTROL_BUCKET` and `LANDING_BUCKET` are the same name.

`OS_API_KEY` is set from Vault straight into the environment, as other CH Lambdas do
(for example `companieshouse/acsp-aml-ingestion-terraform` `API_KEY`).

## Deviations from the design

* Names are `address-lookup-ngd-<name>-<env>`, not `address-lookup-ngd-<name>-lambda-v1`:
  `aws/lambda` forces `<function_name>-<environment>`, and all three use the same form.
* Upload runs in the Aurora data subnets, not the application subnets. The data
  subnets are proven to reach Aurora and the S3 gateway endpoint (db-migrate).
* The policies in this group have no `s3:*` and no `Resource "*"`. Two AWS-owned
  parts do: the `aws/lambda` base policy on Upload (`logs:*` actions and
  `ssm:GetParameters`), and `AWSLambdaVPCAccessExecutionRole` (ENI `ec2:Describe*`
  only works on `*`).
* Trivy `AVD-AWS-0017` (log group CMK) and `AVD-AWS-0066` (X-Ray) are ignored inline,
  with the reason in `unattached.tf`.

## Before the first apply

1. `terraform/groups/s3` (ALS-139) applied: the bucket lookup fails the plan until then.
   It is applied by the `address-lookup-api-data` pipeline, which this pipeline does not wait for.
2. `full_package_id` set in `profiles/<profile>/<env>/vars`.

When Download is released:

3. Vault `applications/<profile>/<env>/common-services-stack/address-lookup-acquisition`
   has `os_api_key`.

When Upload is released:

4. Vault `.../common-services-stack/address-rds` has `upload_username` and
   `upload_password`, and `terraform/groups/aurora` is applied with `upload_enabled = true` (it writes
   `/address-lookup/<env>/db/upload` and lets the Upload role read it through
   the SSM endpoint).
5. The database role `upload_username` exists with the grants the Upload code needs.

## Invoke with a sample event (acceptance check)

Extraction unpacks one FULL version that Download has already landed:

```shell
aws lambda invoke --function-name "address-lookup-ngd-extraction-cidev" \
  --cli-read-timeout 1860 --cli-binary-format raw-in-base64-out \
  --payload '{"mode":"FULL","versions":{"data_package":"<full_package_id>","version_id":"<version>"}}' \
  /tmp/extraction.json && cat /tmp/extraction.json
```

Add Download and Upload here when their code is released; the event shape belongs to the Lambda code.
