# acquisition

Deploys the acquisition Lambdas and their IAM roles (ALS-140,
ALS-145). The `address-lookup-deploy-lambdas` pipeline applies it.

Download and Extraction each run as two functions from one artefact, one per
feed: `cou` (COU, package `26088`, `landing/daily_cou/`) and `monthly` (monthly
FULL, package `26094`, `landing/monthly_full/`). The function reads its feed
and package from its environment.

A function is created only when its release artefact key is set. Extraction is
released (`extraction_artifact_key` is required). `download_artifact_key` and
`upload_artifact_key` default to `null`, so those functions, roles, alarms,
network rules and the OS key lookup are not created until the
pipeline passes a key. Upload also needs `upload_enabled = true` in
`terraform/groups/aurora` first.

| Function | Network | Memory / timeout | Reads | Writes |
|---|---|---|---|---|
| `address-lookup-download-cou-<env>` | No VPC (egress to `api.os.uk`) | 10240 MB / 1800 s | Cursors `26088.json` and `26088.extraction.json`, `landing/daily_cou/26088/`, OS API key | Cursors `26088.json` and `26088.extraction.json`, `landing/daily_cou/26088/` (multipart) |
| `address-lookup-download-monthly-<env>` | No VPC | 10240 MB / 1800 s | Cursors `26094.json` and `26094.extraction.json`, `landing/monthly_full/26094/`, OS API key | Cursors `26094.json` and `26094.extraction.json`, `landing/monthly_full/26094/` (multipart) |
| `address-lookup-extraction-cou-<env>` | No VPC | 10240 MB / 1800 s | Cursor `26088.extraction.json`, `landing/daily_cou/26088/` and its tags | Cursor `26088.extraction.json`, `landing/daily_cou/26088/` (unpacked CSVs) |
| `address-lookup-extraction-monthly-<env>` | No VPC | 10240 MB / 1800 s | Cursor `26094.extraction.json`, `landing/monthly_full/26094/` and its tags | Cursor `26094.extraction.json`, `landing/monthly_full/26094/` (unpacked CSVs) |
| `address-lookup-upload-<env>` | Aurora data subnets | 4096 MB / 1800 s | `landing/daily_cou/26088/` and its tags, upload DB credentials | PostgreSQL (direct, no RDS Proxy) |

Each package has two cursors in `control/cursors/`: `<package>.json`, the last
version Download fully downloaded, and `<package>.extraction.json`, the version
Extraction is unpacking. Download writes both (HANDOVER, ALS-153), Extraction
reads and writes only its own (ALS-154), and Upload has none (ALS-155).
Every function has reserved concurrency 1, because the
cursor is not locked, and async retries of 0: the next run resumes from the
cursor. Each function has an `Errors > 0` alarm to
`common-services-<env>-cloudwatch-alarms-notify-topic`.

All five are plain `aws_lambda_function` resources, as in
`companieshouse/s3-av-scanner`, not `terraform-modules` `aws/lambda`: that module
always attaches a VPC and grants `logs:*` actions and `ssm:GetParameters` on
`Resource "*"`. Each function writes only to its own log group.

## Schedules

This group creates no schedules. Each function's EventBridge Scheduler schedule
(its expression, payload and retry policy) is added by its own ticket: COU
Download ALS-153, COU Extraction ALS-154, Upload ALS-155 and the monthly
functions ALS-157.

## Contract for the Lambda code

| Variable | Functions | Value |
|---|---|---|
| `CONTROL_BUCKET`, `LANDING_BUCKET` | all | `address-lookup-<env>-acquisition` (one bucket, `terraform/groups/s3`) |
| `CONTROL_PREFIX`, `LANDING_PREFIX` | all | `control/`, `landing/` |
| `CURSOR_PREFIX` | all | `control/cursors/` |
| `FEED` | all | `COU` or `MONTHLY` |
| `OS_PACKAGE_ID` | all | `26088` (COU) or `26094` (monthly), from `os_package_ids` |
| `OS_PACKAGES` | all | `<package>=<feed prefix>`, for example `26088=daily_cou`. What the code on main reads until it moves to `FEED` and `OS_PACKAGE_ID`; remove it then |
| `OS_API_KEY` | download | The Secrets Manager secret **name** (`os_api_key_secret_name`, default `address-lookup/<env>/os-api-key`). The code reads it through `/aws/reference/secretsmanager/<name>` (ALS-142) |
| `FULL_PACKAGE_ID`, `FULL_CONTROL_PREFIX`, `FULL_LANDING_PREFIX` | extraction-monthly | `26094`, `control/`, `landing/` (read by the FULL extraction code on main) |
| `DB_CREDENTIALS_PARAMETER` | upload | `/address-lookup/<env>/db/upload` (SecureString `{"username","password","jdbcUrl"}`) |
| `AWS_ENDPOINT_URL_SSM` | upload | The aurora group's SSM endpoint (private DNS is off) |

IAM limits each function to:

* its package's cursors: both for Download, the extraction cursor for
  Extraction, none for Upload;
* its own package under its feed, `landing/<feed>/<package>/*`. Packages,
  manifests and unpacked CSVs must live there. Upload only reads;
* `s3:ListBucket` only with a `prefix` of its cursors or its package prefix;
* versioned reads (`s3:GetObjectVersion`, and `s3:GetObjectVersionTagging` for
  the GuardDuty tag check in Extraction and Upload), because the code reads by
  `versionId`;
* `s3:PutObjectTagging` for Download, which tags each ZIP `retention=download`
  so the `terraform/groups/s3` lifecycle rule expires it;
* for Download, `ssm:GetParameter` on the secret's
  `/aws/reference/secretsmanager/` path, `secretsmanager:GetSecretValue` on the
  secret, and `kms:Decrypt` through Secrets Manager if the secret has a
  customer managed key.

## Deviations from the design

* Names are `address-lookup-<name>-<env>`, the `<function_name>-<environment>`
  form of `aws/lambda`, so all five match the other groups.
* Upload runs in the Aurora data subnets, not the application subnets. The data
  subnets are proven to reach Aurora and the S3 gateway endpoint (db-operation).
* The policies in this group have no `s3:*` and no `Resource "*"`, with one
  exception. Upload is in a VPC, so the Lambda service needs the network
  interface actions (`ec2:CreateNetworkInterface`, `ec2:DescribeNetworkInterfaces`
  and others), which AWS requires on `*`. A Deny with `lambda:SourceFunctionArn`
  stops Upload's own code from using them (`iam.tf`, `vpc_access`).
* Trivy `AVD-AWS-0017` (log group CMK), `AVD-AWS-0066` (X-Ray) and `AVD-AWS-0057`
  (the network interface actions above) are ignored inline, with the reason.

## Before the first apply

1. `terraform/groups/s3` (ALS-139) applied: the bucket lookup fails the plan until then.
   It is applied by the `address-lookup-api-data` pipeline.

When Download is released:

2. The Secrets Manager secret `address-lookup/<env>/os-api-key` (or
   `os_api_key_secret_name`) exists and holds the OS Data Hub API key. No
   Terraform creates it, so the key never reaches the state. The plan fails
   until it exists.

When Upload is released:

3. Vault `.../common-services-stack/address-rds` has `upload_username` and
   `upload_password`, and `terraform/groups/aurora` is applied with `upload_enabled = true` (it writes
   `/address-lookup/<env>/db/upload` and lets the Upload role read it through
   the SSM endpoint).
4. The database role `upload_username` exists with the grants the Upload code needs.

## Invoke with a sample event (acceptance check)

Extraction unpacks one monthly FULL version that Download has already landed:

```shell
aws lambda invoke --function-name "address-lookup-extraction-monthly-cidev" \
  --cli-read-timeout 1860 --cli-binary-format raw-in-base64-out \
  --payload '{"mode":"FULL","versions":{"data_package":"26094","version_id":"<version>"}}' \
  /tmp/extraction.json && cat /tmp/extraction.json
```

The Supply pipeline (ALS-150) sends the same event to
`address-lookup-download-monthly-<env>` and then to
`address-lookup-extraction-monthly-<env>`.
