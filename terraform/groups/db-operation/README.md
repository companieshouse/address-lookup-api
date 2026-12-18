# db-operation

Deploys the Flyway migration Lambda `address-lookup-db-operation-<env>` for the
address-lookup Aurora cluster (`<env>-address-rds`) in cidev, staging and live.

The `address-lookup-api` Concourse pipeline invokes the function
synchronously:

- `<env>-db-operation-migrate` runs `info`, `migrate` and `info` with the recorded
  `address-lookup/db-schema-snapshots/<tag>.zip`.
- `cidev-apply`, `staging-apply` and `live-apply` run `info` (check-db-schema).
- `<env>-db-operation-repair` is break-glass only.

Nothing else triggers it.

A snapshot is created when a change to `database/migrations/` is merged to
main. `db-snapshot-release` then creates the next `address-lookup-db-X.Y.Z`
tag, using the major and minor versions in `database/version`, and
`gather-snapshot` uploads `address-lookup/db-schema-snapshots/<tag>.zip`. To change
the major or minor version, edit `database/version`.

```
Concourse (env AWS keys) ──────lambda:InvokeFunction──▶ address-lookup-db-operation-<env>
                                                          │  data subnets, own SG, no internet egress
                       ┌──────────────────────────────────┼──────────────────────────────┐
                 443 ▼ S3 gateway endpoint          443 ▼ SSM interface endpoint    5432 ▼ Aurora SG
          shared-services configs bucket       /address-lookup/<env>/db/       <env>-address-rds
        address-lookup/db-schema-snapshots/*        schema-owner                  (addressdb)
```

## What it creates

| Requirement (ALS-87) | Implementation |
|---|---|
| Function, java25, handler, 1024 MB, 30 min | `aws_lambda_function.db_operation` (plain resources, not terraform-modules `aws/lambda`; see Deviations), artefact `address-lookup-api/address-lookup-db-operation-<version>.zip` from the release bucket, produced by `lambdas/db-operation` and released by the pipeline's `db-operation-lambda-release` job |
| Reserved concurrency 1 | `reserved_concurrent_executions = 1`. Async retries are 0. |
| Env `SNAPSHOT_BUCKET`, `DB_CREDENTIALS_PARAMETER`, `LOCK_TIMEOUT=10s`, `ALLOW_REPAIR=false`, `ALLOW_FULL_LOAD` (`allow_full_load`, default false), `LANDING_BUCKET` | `environment.variables`, plus `AWS_ENDPOINT_URL_SSM` (see Network) |
| No triggers | No event source mappings, EventBridge rules, schedules or SNS/SQS subscriptions are declared |
| Invoke only by that environment's Concourse | No resource policy. Concourse invokes it in the same account with that environment's AWS keys, whose IAM permissions allow it. See "Anyone else → AccessDenied" below. |
| Private subnets, own SG, no internet route | Data subnets (`data_subnet_pattern` from Vault). The SG has no internet egress. Its only egress rules go to Aurora 5432, the S3 gateway prefix list 443, the SSM endpoint SG 443 and DNS 53 (udp/tcp) to the VPC's DHCP resolvers (/32 each), which the SSM endpoint name needs. |
| Aurora allows 5432 from it | `aws_vpc_security_group_ingress_rule.aurora_from_lambda` on `<env>-address-rds-rds-sg` |
| Endpoints S3 gateway, SSM, KMS, Logs | S3 gateway: the VPC's existing one, looked up. SSM: created by `terraform/groups/aurora` (`address-lookup-<env>-ssm`) and looked up by Name tag; this group adds the ingress rule from the function's SG. KMS and Logs: not needed (see Network). |
| IAM S3 Get on `address-lookup/db-schema-snapshots/*`, Get, GetObjectTagging and List on the acquisition bucket's `landing/monthly_full/*` (FULL load), `ssm:GetParameter` on the one parameter, `kms:Decrypt` on the parameters key | `data.aws_iam_policy_document.db_operation`, the role's inline policy `<function>-policy` (also writes the function's own log group) |
| Credentials | SecureString `/address-lookup/<env>/db/schema-owner` = `{"username","password","jdbcUrl"}`, written from Vault by `terraform/groups/aurora` (`module.credentials`, terraform-modules `aws/parameter-store`) and encrypted with `alias/<aws_profile>/environment-services-kms`. See [Schema-owner credentials (ALS-88)](#schema-owner-credentials-als-88) |
| Log group | `aws_cloudwatch_log_group.db_operation` (`/aws/lambda/address-lookup-db-operation-<env>`), retention `lambda_logs_retention_days` (90) |
| Errors > 0 alarm to the team channel | `aws_cloudwatch_metric_alarm.errors` → `common-services-<env>-cloudwatch-alarms-notify-topic` (override with `alarm_topic_name`) |

### Deviations from the ticket, and why

- **Function name.** The ticket asks for `address-lookup-<env>-db-operation`.
  The function was first built with the org `aws/lambda` module, which names
  functions `<function_name>-<environment>`, so it is
  `address-lookup-db-operation-<env>`. The pipeline uses this name, so it is kept.
- **No terraform-modules `aws/lambda`.** That module grants `logs:*` actions
  and `ssm:GetParameters` on `Resource "*"` and attaches
  `AWSLambdaVPCAccessExecutionRole`. This group uses plain resources with the
  same names and tags; `moved` blocks keep the function, role, security group and
  log group. The role has two inline policies:
  - `<function>-policy`: the grants above, on named resources only.
  - `<function>-vpc-access`: the network interface actions Lambda needs to
    run in the VPC. EC2 does not support resource-level permissions for them,
    so they are on `Resource "*"`. A Deny with `lambda:SourceFunctionArn`
    stops the function code using them (AWS sets that key only on calls made
    with the function's credentials). This is the only `*` in the role. The
    policy comes from `terraform/groups/module-lambda-vpc-access`, shared with
    the aurora and acquisition groups.
  The trust policy allows `lambda.amazonaws.com` only with `aws:SourceAccount`
  set to this account.
  The SSM endpoint policy (aurora group) also allows this role only
  `GetParameter` on the schema-owner parameter.
- **No KMS or Logs endpoints.**
  - Parameter Store decrypts the SecureString server-side (`WithDecryption`),
    using the role's `kms:Decrypt` grant, so the function never calls KMS.
  - The snapshot bucket (the shared-services configs bucket) uses SSE-S3, so
    S3 needs no KMS call either.
  - Lambda ships the function's logs itself, outside the VPC.
- **SSM endpoint private DNS is off.** The VPC is shared. With private DNS on,
  every SSM call in the VPC (ECS agents, other services) would resolve to an
  endpoint that admits only the migration Lambdas. The function is instead given
  `AWS_ENDPOINT_URL_SSM`, which the AWS SDK for Java 2.x honours.
- **"Anyone else → AccessDenied".**
  - The function has no resource policy. Concourse invokes it with the
    environment's own AWS keys (`((secrets.<account>-aws-access-key-id))`), and
    in the same account those keys' IAM permissions are enough. A resource
    policy can only Allow, so adding one for Concourse would not stop anyone.
  - Cross-account principals get AccessDenied. Same-account principals whose
    identity policies allow `lambda:InvokeFunction` (for example SSO
    administrator roles) can still invoke it.
  - To close this completely, add an explicit Deny for
    `arn:aws:lambda:*:*:function:address-lookup-db-operation-*` to the SSO
    permission sets, or as an SCP with an exception for the Concourse identity.
- **"Only db-operation, Import and API reach Aurora".** This group adds only the
  db-operation rule. The API and Import ingress rules belong to the groups that
  own those services. The Aurora SG has no ingress rules today (cidev, checked
  2026-10-14).

## Prerequisites

1. `terraform/groups/aurora` is applied (ALS-90). It creates the cluster, the
   schema-owner role, the `/address-lookup/<env>/db/schema-owner` parameter and
   the SSM endpoint. This group looks up the cluster, its SG, the endpoint and
   the endpoint's SG; the plan fails if they don't exist, with
   `no matching EC2 VPC Endpoint found` (`data.aws_vpc_endpoint.ssm`) and
   `no matching EC2 Security Group found` (`data.aws_security_group.ssm_endpoint`).
   Merge and apply ALS-90 (`cidev-aurora-apply`) before this group.
2. Vault `applications/<aws_profile>/<env>/common-services-stack/address-rds`
   holds `schema_owner_username` and `schema_owner_password` (read by the
   aurora group) and the existing `data_subnet_pattern` (read here).
   To rotate the password, follow [Rotation](#rotation).
3. The VPC has an S3 gateway endpoint associated with the data subnets' route
   tables. It is looked up; the plan fails if it is missing.
4. The release `address-lookup-api/address-lookup-db-operation-<version>.zip`
   exists in the shared-services release bucket. To produce it, push a
   `db-operation-lambda-X.Y.Z` release for `lambdas/db-operation`
   (`make package-db-operation-lambda`). No CA bundle is needed: the jdbcUrl the
   aurora group writes uses `sslmode=require`.
5. The shared-services configs bucket policy grants this function's role
   (`address-lookup-db-operation-<env>-lambda-role`) `s3:GetObject` and
   `s3:GetObjectVersion` on `address-lookup/db-schema-snapshots/*` (statement
   `GetAddressLookupDbSnapshots` in aws-shared-services-infrastructure-terraform).
   The role's own IAM grant is not enough for a cross-account read.

## Deployment

Pipeline `address-lookup-deploy-lambdas`:

| Environment | Jobs |
|---|---|
| cidev (plan automatic, apply manual) | `cidev-db-operation-plan`, then `cidev-db-operation-apply` |
| staging (manual) | `staging-db-operation-plan`, then `staging-db-operation-apply` |
| live (manual) | `live-db-operation-plan`, then `live-db-operation-apply` |

- staging and live take the exact Lambda release and terraform that the
  previous environment applied.
- `<env>-db-operation-migrate` will not run until its environment's apply has succeeded.

Locally:

```sh
terraform init -backend-config=... && terraform plan \
  -var-file=profiles/development-eu-west-2/cidev/vars \
  -var release_bucket_name=... -var release_artifact_key=... -var snapshot_bucket_name=...
```

## Verifying the acceptance criteria

Run these from the environment's account (`F=address-lookup-db-operation-<env>`).

```sh
# info from Concourse returns SUCCESS (run with the Concourse credentials, or
# re-run the <env>-db-operation-migrate job and read its info output)
aws lambda invoke --function-name "$F" --cli-binary-format raw-in-base64-out \
  --payload '{"command":"info","key":"address-lookup/db-schema-snapshots/<tag>.zip","versionId":"<versionId>","sha256":"<sha256>"}' out.json
cat out.json        # "status":"SUCCESS", schemaVersion, pending

# Anyone else gets AccessDenied: there is no resource policy (ResourceNotFoundException),
aws lambda get-policy --function-name "$F"
# ...so from another account, or a role with no lambda:InvokeFunction grant:
aws lambda invoke --function-name "arn:aws:lambda:eu-west-2:<account>:function:$F" out.json   # AccessDeniedException

# No triggers
aws lambda list-event-source-mappings --function-name "$F" --query 'EventSourceMappings' # []
aws events list-rule-names-by-target --target-arn "$(aws lambda get-function --function-name "$F" --query Configuration.FunctionArn --output text)" # []

# Only db-operation (and, once their groups add them, Import and API) reach Aurora
SG=$(aws ec2 describe-security-groups --filters Name=group-name,Values=<env>-address-rds-rds-sg --query 'SecurityGroups[0].GroupId' --output text)
aws ec2 describe-security-group-rules --filters Name=group-id,Values="$SG" \
  --query 'SecurityGroupRules[?!IsEgress].[FromPort,ReferencedGroupInfo.GroupId,CidrIpv4,Description]' --output table

# No internet access: the function SG's egress is only Aurora, the S3 prefix list, the SSM endpoint SG and DNS to the VPC resolvers
LSG=$(terraform output -raw security_group_id)
aws ec2 describe-security-group-rules --filters Name=group-id,Values="$LSG" \
  --query 'SecurityGroupRules[?IsEgress].[FromPort,ReferencedGroupInfo.GroupId,PrefixListId,CidrIpv4]' --output table

# Concurrency 1: a second simultaneous invocation is throttled (TooManyRequestsException)
aws lambda get-function-concurrency --function-name "$F"   # ReservedConcurrentExecutions: 1
```

## Schema-owner credentials (ALS-88)

The function reads `/address-lookup/<env>/db/schema-owner` itself, with
`ssm:GetParameter` and `WithDecryption`, on every invocation. The password
therefore never appears in the invocation payload, the response or the
pipeline logs.

| | |
|---|---|
| Source | Vault `applications/<aws_profile>/<env>/common-services-stack/address-rds`, keys `schema_owner_username` and `schema_owner_password`. This is the schema-owner role: it owns the application schemas, runs DDL, and is used only by this function. It is not the Aurora master user. |
| Parameter | `/address-lookup/<env>/db/schema-owner`, type `SecureString`, encrypted with the customer-managed key `alias/<aws_profile>/environment-services-kms` |
| Value | `{"username": "<schema owner>", "password": "<from Vault>", "jdbcUrl": "jdbc:postgresql://<writer endpoint>:5432/addressdb?sslmode=require"}` |
| Endpoint | The cluster (writer) endpoint, `module.aurora_postgres.cluster_endpoint` in the aurora group, never the reader |
| TLS | `sslmode=require`: the connection is always encrypted, with no CA file in the repo or the zip. The cluster enforces TLS (`rds.force_ssl=1`, `ssl_min_protocol_version=TLSv1.3`). |
| Writer | **Terraform**: `terraform/groups/aurora`'s `module.credentials`, run by the pipeline's aurora plan/apply jobs. It writes the master parameter (`/address-lookup/<env>/db/master`, read only by the ALS-90 bootstrap Lambda) in the same place, so one group owns every database credential and the role's password is set in the same apply. This is the platform standard (the org `aws/parameter-store` module). It replaces the drawn option of Concourse running `aws ssm put-parameter`, so Concourse needs no `ssm:PutParameter`. |
| Reader | The function's role: `ssm:GetParameter` on this parameter only, and `kms:Decrypt`. The SSM endpoint's policy admits this role for this parameter only (and the bootstrap Lambda's role for the master and schema-owner parameters). |

Text to record on the ticket: *"Writer: Terraform (terraform/groups/aurora,
terraform-modules aws/parameter-store) reading Vault, applied by the
address-lookup-api pipeline's aurora jobs. Key: the shared
environment-services-kms customer-managed key."*

### Known gaps

- **The key is shared.** `environment-services-kms` is the account's standard
  key for service parameters (org convention, chosen over a dedicated key). Any
  role in the account that has both `ssm:GetParameter` on this name (or `*`) and
  `kms:Decrypt` on that key can read the value, for example administrator
  roles and possibly other services' roles. This group grants only the
  migration Lambdas' roles. Nothing here denies other roles. A dedicated key whose
  policy allows `Decrypt` only to the function (via SSM) would close this.
- **The writer can also read.** Terraform reads the parameter back on every
  plan, so the principal that runs it (Concourse) needs `kms:Decrypt` too. This
  applies to any Terraform writer.
- **The plan and state contain the value.** The plan shows
  `(sensitive value)`, but the plan zip in the `<env>.terraform-plans` bucket and
  the state file hold it in plain text, as for every Terraform-managed secret.

### Rotation

1. Change `schema_owner_password` in Vault. Use `vault kv patch` or the UI;
   `put` would wipe the other keys.
2. Plan and apply the aurora group. In one apply it overwrites the parameter
   (`aws_ssm_parameter` updated in place) and re-runs the ALS-90 bootstrap,
   whose trigger is the password's hash, which sets the role's new password.
   The aurora plan jobs don't run on a Vault change, so trigger them by hand.
3. Nothing in this group changes and the function is not redeployed. Its next
   invocation reads the new value, so `info` succeeds.

Don't run `<env>-db-operation-migrate` while the aurora apply is in progress.

### Verifying the ALS-88 acceptance criteria

```sh
N=/address-lookup/<env>/db/schema-owner
# SecureString with the customer-managed key
aws ssm describe-parameters --parameter-filters Key=Name,Values="$N" \
  --query 'Parameters[0].[Type,KeyId]' --output text
aws kms describe-key --key-id alias/<aws_profile>/environment-services-kms --query KeyMetadata.KeyManager   # "CUSTOMER"

# JSON has the fields (prints key names only, never the values)
aws ssm get-parameter --name "$N" --with-decryption --query Parameter.Value --output text | jq -r 'keys[]'

# Writer and readers: the function's role policy, and who else could decrypt
aws iam list-role-policies --role-name "$(terraform output -raw lambda_role_arn | cut -d/ -f2)"
aws kms get-key-policy --key-id <key id> --policy-name default

# Never in pipeline output: the plan/apply logs show (sensitive value) and
# <env>-db-operation-migrate prints only named fields of the function's response.
```

<!-- BEGIN_TF_DOCS -->
## Requirements

| Name | Version |
|------|---------|
| <a name="requirement_terraform"></a> [terraform](#requirement\_terraform) | >= 1.3, < 2.0 |
| <a name="requirement_aws"></a> [aws](#requirement\_aws) | 6.75.0 |
| <a name="requirement_vault"></a> [vault](#requirement\_vault) | 5.14.0 |

## Providers

| Name | Version |
|------|---------|
| <a name="provider_aws"></a> [aws](#provider\_aws) | 6.75.0 |
| <a name="provider_vault"></a> [vault](#provider\_vault) | 5.14.0 |

## Modules

| Name | Source | Version |
|------|--------|---------|
| <a name="module_db_operation_vpc_access"></a> [db\_operation\_vpc\_access](#module\_db\_operation\_vpc\_access) | ../module-lambda-vpc-access | n/a |
| <a name="module_iac_tags"></a> [iac\_tags](#module\_iac\_tags) | git@github.com:companieshouse/terraform-modules//aws/tagging/iac | 1.0.442 |
| <a name="module_owner_tags"></a> [owner\_tags](#module\_owner\_tags) | git@github.com:companieshouse/terraform-modules//aws/tagging/owner | 1.0.442 |

## Resources

| Name | Type |
|------|------|
| [aws_cloudwatch_log_group.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/cloudwatch_log_group) | resource |
| [aws_cloudwatch_metric_alarm.errors](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/cloudwatch_metric_alarm) | resource |
| [aws_iam_role.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role) | resource |
| [aws_iam_role_policy.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role_policy) | resource |
| [aws_lambda_function.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function) | resource |
| [aws_lambda_function_event_invoke_config.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function_event_invoke_config) | resource |
| [aws_security_group.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/security_group) | resource |
| [aws_vpc_security_group_egress_rule.lambda_dns](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.lambda_to_aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.lambda_to_s3](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.lambda_to_ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_ingress_rule.aurora_from_lambda](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_ingress_rule) | resource |
| [aws_vpc_security_group_ingress_rule.ssm_endpoint_from_lambda](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_ingress_rule) | resource |
| [aws_caller_identity.current](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/caller_identity) | data source |
| [aws_iam_policy_document.db_operation](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_iam_policy_document.lambda_assume_role](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_kms_key.parameters](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/kms_key) | data source |
| [aws_rds_cluster.aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/rds_cluster) | data source |
| [aws_security_group.aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/security_group) | data source |
| [aws_security_group.ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/security_group) | data source |
| [aws_sns_topic.alarms](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/sns_topic) | data source |
| [aws_subnets.data](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/subnets) | data source |
| [aws_vpc.vpc](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc) | data source |
| [aws_vpc_dhcp_options.vpc](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_dhcp_options) | data source |
| [aws_vpc_endpoint.s3](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_endpoint) | data source |
| [aws_vpc_endpoint.ssm](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_endpoint) | data source |
| [vault_generic_secret.database_secrets](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |
| [vault_generic_secret.stack_secrets](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |

## Inputs

| Name | Description | Type | Default | Required |
|------|-------------|------|---------|:--------:|
| <a name="input_alarm_topic_name"></a> [alarm\_topic\_name](#input\_alarm\_topic\_name) | The SNS topic the Errors alarm notifies. Defaults to the stack's common-services-<environment>-cloudwatch-alarms-notify-topic | `string` | `null` | no |
| <a name="input_allow_full_load"></a> [allow\_full\_load](#input\_allow\_full\_load) | Whether the full-import and full-build-indexes commands may change data (ALLOW\_FULL\_LOAD). Keep false except while the manual FULL load runs | `bool` | `false` | no |
| <a name="input_aws_profile"></a> [aws\_profile](#input\_aws\_profile) | The AWS profile name; used as a prefix for Vault secrets | `string` | n/a | yes |
| <a name="input_aws_region"></a> [aws\_region](#input\_aws\_region) | The AWS region in which resources will be created | `string` | `"eu-west-2"` | no |
| <a name="input_environment"></a> [environment](#input\_environment) | The environment name to be used when creating AWS resources | `string` | n/a | yes |
| <a name="input_hashicorp_vault_password"></a> [hashicorp\_vault\_password](#input\_hashicorp\_vault\_password) | The password used when retrieving configuration from Hashicorp Vault | `string` | n/a | yes |
| <a name="input_hashicorp_vault_username"></a> [hashicorp\_vault\_username](#input\_hashicorp\_vault\_username) | The username used when retrieving configuration from Hashicorp Vault | `string` | n/a | yes |
| <a name="input_lambda_handler_name"></a> [lambda\_handler\_name](#input\_lambda\_handler\_name) | The Lambda function entrypoint | `string` | `"uk.gov.companieshouse.addresslookup.dboperation.Handler::handleRequest"` | no |
| <a name="input_lambda_logs_retention_days"></a> [lambda\_logs\_retention\_days](#input\_lambda\_logs\_retention\_days) | The number of days to retain the function's logs in CloudWatch | `number` | `90` | no |
| <a name="input_lambda_memory_size"></a> [lambda\_memory\_size](#input\_lambda\_memory\_size) | The amount of memory made available to the Lambda function at runtime in megabytes | `number` | `1024` | no |
| <a name="input_lambda_runtime"></a> [lambda\_runtime](#input\_lambda\_runtime) | The Lambda managed runtime | `string` | `"java25"` | no |
| <a name="input_lambda_timeout_seconds"></a> [lambda\_timeout\_seconds](#input\_lambda\_timeout\_seconds) | The amount of time the Lambda function is allowed to run before being stopped. Concourse invokes it with --cli-read-timeout 1860 | `number` | `1800` | no |
| <a name="input_lock_timeout"></a> [lock\_timeout](#input\_lock\_timeout) | PostgreSQL lock\_timeout for each migration (LOCK\_TIMEOUT) | `string` | `"10s"` | no |
| <a name="input_release_artifact_key"></a> [release\_artifact\_key](#input\_release\_artifact\_key) | Key of the Lambda code object (address-lookup-db-operation-<version>.zip) in the release bucket | `string` | n/a | yes |
| <a name="input_release_bucket_name"></a> [release\_bucket\_name](#input\_release\_bucket\_name) | The name of the S3 bucket containing the Lambda release artefact | `string` | n/a | yes |
| <a name="input_snapshot_bucket_name"></a> [snapshot\_bucket\_name](#input\_snapshot\_bucket\_name) | The versioned shared-services configs bucket the Concourse gather-snapshot job writes Flyway snapshots to (SNAPSHOT\_BUCKET) | `string` | n/a | yes |
| <a name="input_snapshot_prefix"></a> [snapshot\_prefix](#input\_snapshot\_prefix) | The key prefix of the db schema snapshots in the snapshot bucket; the function can read nothing else | `string` | `"address-lookup/db-schema-snapshots"` | no |

## Outputs

| Name | Description |
|------|-------------|
| <a name="output_credentials_parameter_name"></a> [credentials\_parameter\_name](#output\_credentials\_parameter\_name) | The SecureString holding the schema owner's username, password and jdbcUrl |
| <a name="output_lambda_function_name"></a> [lambda\_function\_name](#output\_lambda\_function\_name) | The function the environment's db-operation migrate, repair and API check-db-schema jobs invoke |
| <a name="output_lambda_role_arn"></a> [lambda\_role\_arn](#output\_lambda\_role\_arn) | The function's execution role |
| <a name="output_security_group_id"></a> [security\_group\_id](#output\_security\_group\_id) | The function's security group; Aurora admits it on the database port |
| <a name="output_ssm_endpoint_dns_name"></a> [ssm\_endpoint\_dns\_name](#output\_ssm\_endpoint\_dns\_name) | The SSM interface endpoint the function uses (terraform/groups/aurora; private DNS is off) |
<!-- END_TF_DOCS -->
