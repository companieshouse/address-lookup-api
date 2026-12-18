# terraform/groups/aurora

The address lookup Aurora PostgreSQL cluster, and everything the database needs before the first
Flyway run (ALS-90): PostGIS, the schema-owner role, TLS 1.3 only, and the credentials both
migration Lambdas read from Parameter Store.

## What it creates

| What | Details |
|------|---------|
| Aurora cluster | `<env>-address-rds`, database `addressdb`, terraform-modules `aws/aurora`. |
| S3 import | `rds.allowed_extensions` permits `aws_s3` and `aws_commons`; Aurora security-group egress on TCP 443 to the regional AWS-managed S3 prefix list. Confirm a route to S3 exists from the database subnets and any endpoint policy permits the acquisition bucket. The `s3Import` role (`address-lookup-<env>-s3-import`, `s3-import.tf`) is created and associated here; it can list and read `landing/` in `address-lookup-<env>-acquisition` (`terraform/groups/s3`) and decrypt with `alias/<aws_profile>/environment-services-kms`. The bootstrap installs `aws_s3` (with `aws_commons`) and lets the schema owner run it. |
| TLS | Cluster parameter group: `rds.force_ssl=1`, `ssl_min_protocol_version=TLSv1.3` (the agreed post-quantum readiness step). Both the master and schema-owner jdbcUrls use `sslmode=require`: always encrypted, with no CA file in the repo or the Lambda zips. The cluster refuses non-TLS and pre-1.3 connections. |
| db-bootstrap Lambda | `address-lookup-db-bootstrap-<env>` (code: `lambdas/db-bootstrap`). No CIDR egress to the internet: only Aurora (5432), the SSM endpoint (443) and DNS (53 udp/tcp) to the VPC's DHCP resolvers (/32 each). No event sources or invoke permissions. Plain resources, not terraform-modules `aws/lambda` (that module grants logs and `ssm:GetParameters` on `Resource "*"`); `moved` blocks keep the function, role, security group and log group. The role's only `*` is the network interface actions Lambda needs in a VPC, with a Deny on `lambda:SourceFunctionArn` so the function code cannot use them. |
| Credentials | SecureStrings `/address-lookup/<env>/db/master`, `/address-lookup/<env>/db/schema-owner` and (when `upload_enabled`) `/address-lookup/<env>/db/upload` = `{"username","password","jdbcUrl"}` (writer endpoint), written from Vault by `module.credentials` and encrypted with `alias/<aws_profile>/environment-services-kms`. |
| SSM endpoint | Interface endpoint `address-lookup-<env>-ssm` (private DNS off) and its security group `address-lookup-<env>-ssm-endpoint`. Its policy lets the bootstrap Lambda read the master and schema-owner parameters, the db-operation Lambda's role read only the schema owner's, and (when `upload_enabled`) the acquisition Upload Lambda's role read only the upload parameter. `terraform/groups/db-operation` and `terraform/groups/acquisition` look both up by Name tag. |
| Bootstrap run | `aws_lambda_invocation.db_bootstrap` runs `{"command":"bootstrap"}` on the first apply and whenever the release, the cluster, the schema owner's credentials or the TLS settings change. A failure fails the apply. |

### What the bootstrap does

Connected as the master user (the only code that uses it):

1. `CREATE EXTENSION IF NOT EXISTS postgis`, as `rds_superuser`, so the V2026.001 baseline's own
   `CREATE EXTENSION IF NOT EXISTS postgis` is a no-op.
2. Creates the schema-owner role (or, on a re-run, updates it): `LOGIN`, password set with a client-side
   SCRAM-SHA-256 hash so the plaintext never reaches the server's logs, `CONNECT, CREATE` on the database
   (to create the six schemas) and `USAGE, CREATE` on schema `public` (PostgreSQL 15+ no longer grants
   that to everyone; Flyway keeps `flyway_schema_history` there unless told otherwise). Not a superuser,
   not in `rds_superuser`, not the master user.
3. On Aurora (where `aws_s3` is available), `CREATE EXTENSION IF NOT EXISTS aws_s3 CASCADE`, which also
   installs `aws_commons`, then grants the schema owner `USAGE` on both schemas and `EXECUTE` on all their
   functions, so it can run the FULL import. Local PostgreSQL skips this step.
4. Verifies, and fails the invocation if anything is wrong:
   * `postgis` is in `pg_extension`
   * on Aurora, `aws_s3` is in `pg_extension` and the owner has `USAGE` on `aws_s3` and `aws_commons` and
     `EXECUTE` on all their functions (reported as `awsS3Version`; `null` on local PostgreSQL)
   * the owner exists, can log in, isn't a superuser or in `rds_superuser`, isn't the master user, and has the grants above
   * the database is **EMPTY** (no schemas or relations except PostGIS's own) or **MIGRATED**
     (`flyway_schema_history` exists). **NOT_EMPTY** fails with the offending objects listed, because Flyway
     would stop with a "non-empty schema" error
   * when **MIGRATED**, the report shows the latest applied version (`flywayVersion`) and the number of failed rows
     in `flyway_schema_history` (`failedMigrations`, reported only). These are read as the schema owner, because the
     master (`rds_superuser`, not a superuser) cannot read the owner's `flyway_schema_history`
   * `ssl_min_protocol_version` is `TLSv1.3`, and its own connection uses TLS 1.3
   * a client without TLS is refused. Aurora applies `rds.force_ssl` through pg_hba.conf and doesn't expose it as a
     setting, so the probe sends a startup message for the role `address_lookup_tls_probe` (it need not exist)
     and expects SQLSTATE 28000 ("no pg_hba.conf entry ..., SSL off" or "..., no encryption"). It never sends a password.
   * a client limited to TLS 1.2 is refused and one limited to TLS 1.3 is accepted (PostgreSQL SSLRequest
     then a handshake pinned to one version, stopped at the server certificate so it needs no CA file; no credentials are sent).
     These probes check protocol support only, not endpoint identity.

It never creates application schemas or tables: those all come from Flyway, starting at V2026.001.

## Local tests

Run `make test-db-bootstrap` for the Lambda's unit tests; no Docker or database is required.
Run `make test-db-bootstrap-integration` separately for the PostgreSQL/PostGIS and Flyway
integration test, which requires Docker.

## Prerequisites

* **Vault**, at `applications/<aws_profile>/<env>/common-services-stack/address-rds`, next to
  `master_username`/`master_password`:

  ```sh
  vault kv patch applications/<aws_profile>/<env>/common-services-stack/address-rds \
    schema_owner_username=address_lookup_owner \
    schema_owner_password="$(openssl rand -base64 33 | tr -d '/+=' | cut -c1-40)"
  ```

  When the Upload Lambda is released, the acquisition Upload Lambda's login (ALS-140), written to
  `/address-lookup/<env>/db/upload` once `upload_enabled = true`.
  The bootstrap does not create this role; it must exist in the database with the grants Upload needs:

  ```sh
  vault kv patch applications/<aws_profile>/<env>/common-services-stack/address-rds \
    upload_username=address_lookup_upload \
    upload_password="$(openssl rand -base64 33 | tr -d '/+=' | cut -c1-40)"
  ```

* **The db-bootstrap release** `address-lookup-db-bootstrap-<version>.zip` in the release bucket
  (Concourse `db-bootstrap-lambda-release` job, from a `db-bootstrap-lambda-X.Y.Z` tag).
* **No CA bundle.** The master jdbcUrl uses `sslmode=require` (the bootstrap Lambda also accepts
  `verify-ca` and `verify-full`). Only the standard `LibPQFactory` and `DefaultJavaSSLFactory`
  implementations are allowed; `sslfactoryarg` and `sslhostnameverifier` URL options are rejected.
* **An empty database.** Only `postgis` may be installed beforehand. If the bootstrap reports
  NOT_EMPTY, remove the listed objects (no environment holds address lookup objects yet) and apply again.

## Deployment

The pipeline's aurora plan/apply jobs pass `release_bucket_name` and `db_bootstrap_release_artifact_key`.
Apply this group **before** `terraform/groups/db-operation` and `terraform/groups/acquisition`, which look up
the SSM endpoint and the schema-owner and upload parameters created here. With `upload_enabled = true`
(default `false`, while Upload is a placeholder), Vault must have `upload_username` and `upload_password`
before this group is planned.

Note: this branch is based on ALS-81, so the first apply also upgrades the engine to 18.6.

## Rotation

Change `schema_owner_password` in Vault, then plan/apply this group. The parameter is overwritten, the
bootstrap re-runs (its trigger is the password's SHA-256) and sets the new password on the role. Both
Lambdas read the parameter on every invocation, so nothing is redeployed; the next `<env>-db-schema-migrate` or
`info` uses the new password. Rotating the master password in Vault is applied by the aurora module
and the master parameter in the same apply.

## Rebuilding cidev from scratch

Use this to drop every table in cidev and recreate them. Do not use a Flyway migration for it: a
migration runs in every environment, so staging and live would create, drop and recreate their tables.
Flyway `clean` is disabled in `db-operation` on purpose.

`deletion_protection` is `false` in the cidev profile and `true` in staging and live. Staging and live
can't be deleted this way.

1. Make sure the last `cidev-aurora-apply` ran with `deletion_protection = false`:

   ```sh
   aws rds describe-db-clusters --db-cluster-identifier cidev-address-rds \
     --query 'DBClusters[0].DeletionProtection'   # false
   ```

2. The module takes a final snapshot named `cidev-address-rds-final`. The destroy fails if one already
   exists from an earlier rebuild, so check first and delete the old one if you don't need it:

   ```sh
   aws rds describe-db-cluster-snapshots --db-cluster-snapshot-identifier cidev-address-rds-final
   ```

3. Destroy `db-operation` first. Its security group rules point at the Aurora and SSM endpoint security
   groups, and AWS won't delete those groups while the rules exist. Use the same `TF_VAR_*` values as a
   local plan (Vault credentials, `release_bucket_name`, `release_artifact_key`, `snapshot_bucket_name`):

   ```sh
   terraform-runner -g db-operation -p development-eu-west-2 -e cidev -c destroy
   ```

4. Destroy this group (with `TF_VAR_release_bucket_name` and `TF_VAR_db_bootstrap_release_artifact_key`
   set). Deleting the cluster takes about 10 minutes; the Lambda security groups can take longer while
   AWS releases their network interfaces.

   ```sh
   terraform-runner -g aurora -p development-eu-west-2 -e cidev -c destroy
   ```

5. Rebuild through the pipeline, in order:
   1. `cidev-aurora-plan`, then `cidev-aurora-apply`. The cluster ID changes, so the bootstrap runs on the
      empty database: PostGIS, aws_s3, the schema owner, then verify.
   2. `cidev-s3-plan`, then `cidev-s3-apply`. This re-attaches the `s3Import` role
      (`aws_rds_cluster_role_association.aurora_import`), which was removed with the old cluster.
   3. `address-lookup-deploy-lambdas` `cidev-db-operation-plan`, then `cidev-db-operation-apply`.
   4. `address-lookup-api-data` `cidev-db-operation-migrate`. Flyway creates every table from `V2026.001`.

6. Check: `terraform output -json db_bootstrap_result` shows `databaseState` `EMPTY` (before step 5.4),
   and Flyway `info` shows every migration applied.

The cidev API can't reach the database between steps 3 and 5.4.

## Verifying the acceptance criteria

```sh
ENV=cidev
FN=address-lookup-db-bootstrap-$ENV

# The bootstrap's report from the last apply, or a fresh read-only check:
terraform output -json db_bootstrap_result
aws lambda invoke --function-name "$FN" --cli-binary-format raw-in-base64-out \
  --payload '{"command":"verify"}' /dev/stdout
#   databaseState EMPTY before the first Flyway run, MIGRATED after; postgisVersion and awsS3Version set;
#   schemaOwner != master; plaintext REFUSED; sslMinProtocolVersion "TLSv1.3"; tls12 REFUSED; tls13 ACCEPTED;
#   tables lists every application table and view; once MIGRATED, flywayVersion is set and failedMigrations is 0

# Parameters are SecureStrings with the customer-managed key:
aws ssm describe-parameters --parameter-filters "Key=Name,Option=BeginsWith,Values=/address-lookup/$ENV/db/" \
  --query 'Parameters[].[Name,Type,KeyId]' --output table
```

From a host that can reach the cluster (OpenSSL 1.1.1+; macOS LibreSSL has no `-starttls postgres`):

```sh
HOST=<writer endpoint>
openssl s_client -connect "$HOST:5432" -starttls postgres -tls1_2 </dev/null  # alert protocol version: refused
openssl s_client -connect "$HOST:5432" -starttls postgres -tls1_3 </dev/null  # Protocol: TLSv1.3

# As the master or schema owner:
psql "host=$HOST dbname=addressdb sslmode=require" -c "SELECT extname FROM pg_extension"
psql "host=$HOST dbname=addressdb sslmode=require ssl_max_protocol_version=TLSv1.2" -c 'SELECT 1'  # refused
```

After the first `<env>-db-schema-migrate`, Flyway's `info` shows V2026.001 to V2026.007 applied with no
"non-empty schema" error.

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
| <a name="module_aurora_postgres"></a> [aurora\_postgres](#module\_aurora\_postgres) | git@github.com:companieshouse/terraform-modules//aws/aurora | 1.0.442 |
| <a name="module_credentials"></a> [credentials](#module\_credentials) | git@github.com:companieshouse/terraform-modules//aws/parameter-store | 1.0.442 |
| <a name="module_db_bootstrap_vpc_access"></a> [db\_bootstrap\_vpc\_access](#module\_db\_bootstrap\_vpc\_access) | ../module-lambda-vpc-access | n/a |
| <a name="module_iac_tags"></a> [iac\_tags](#module\_iac\_tags) | git@github.com:companieshouse/terraform-modules//aws/tagging/iac | 1.0.397 |
| <a name="module_owner_tags"></a> [owner\_tags](#module\_owner\_tags) | git@github.com:companieshouse/terraform-modules//aws/tagging/owner | 1.0.397 |

## Resources

| Name | Type |
|------|------|
| [aws_cloudwatch_log_group.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/cloudwatch_log_group) | resource |
| [aws_iam_role.aurora_import](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role) | resource |
| [aws_iam_role.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role) | resource |
| [aws_iam_role_policy.aurora_import](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role_policy) | resource |
| [aws_iam_role_policy.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role_policy) | resource |
| [aws_lambda_function.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function) | resource |
| [aws_lambda_function_event_invoke_config.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_function_event_invoke_config) | resource |
| [aws_lambda_invocation.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/lambda_invocation) | resource |
| [aws_rds_cluster_role_association.aurora_import](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/rds_cluster_role_association) | resource |
| [aws_security_group.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/security_group) | resource |
| [aws_security_group.ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/security_group) | resource |
| [aws_vpc_endpoint.ssm](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_endpoint) | resource |
| [aws_vpc_security_group_egress_rule.aurora_to_s3](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.db_bootstrap_dns](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.db_bootstrap_to_aurora](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_egress_rule.db_bootstrap_to_ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_egress_rule) | resource |
| [aws_vpc_security_group_ingress_rule.aurora_from_db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_ingress_rule) | resource |
| [aws_vpc_security_group_ingress_rule.ssm_endpoint_from_db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/vpc_security_group_ingress_rule) | resource |
| [aws_caller_identity.current](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/caller_identity) | data source |
| [aws_iam_policy_document.aurora_import](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_iam_policy_document.aurora_import_assume_role](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_iam_policy_document.db_bootstrap](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_iam_policy_document.lambda_assume_role](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_iam_policy_document.ssm_endpoint](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |
| [aws_kms_key.parameters](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/kms_key) | data source |
| [aws_prefix_list.s3](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/prefix_list) | data source |
| [aws_subnets.data](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/subnets) | data source |
| [aws_vpc.vpc](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc) | data source |
| [aws_vpc_dhcp_options.vpc](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/vpc_dhcp_options) | data source |
| [vault_generic_secret.aurora](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |
| [vault_generic_secret.stack_secrets](https://registry.terraform.io/providers/hashicorp/vault/latest/docs/data-sources/generic_secret) | data source |

## Inputs

| Name | Description | Type | Default | Required |
|------|-------------|------|---------|:--------:|
| <a name="input_aws_profile"></a> [aws\_profile](#input\_aws\_profile) | The AWS profile to use for authentication, defined in environments vars. | `string` | n/a | yes |
| <a name="input_aws_region"></a> [aws\_region](#input\_aws\_region) | The region in which to provision resources | `string` | `"eu-west-2"` | no |
| <a name="input_db_bootstrap_memory_size"></a> [db\_bootstrap\_memory\_size](#input\_db\_bootstrap\_memory\_size) | Memory, in megabytes, for the db-bootstrap Lambda | `number` | `512` | no |
| <a name="input_db_bootstrap_release_artifact_key"></a> [db\_bootstrap\_release\_artifact\_key](#input\_db\_bootstrap\_release\_artifact\_key) | Key of the db-bootstrap Lambda code (address-lookup-db-bootstrap-<version>.zip) in the release bucket | `string` | n/a | yes |
| <a name="input_db_bootstrap_timeout_seconds"></a> [db\_bootstrap\_timeout\_seconds](#input\_db\_bootstrap\_timeout\_seconds) | Timeout, in seconds, for the db-bootstrap Lambda | `number` | `1800` | no |
| <a name="input_db_operation_function_name"></a> [db\_operation\_function\_name](#input\_db\_operation\_function\_name) | function\_name of the db-operation Lambda (terraform/groups/db-operation); its role may read the schema-owner parameter through the SSM endpoint | `string` | `"address-lookup-db-operation"` | no |
| <a name="input_deletion_protection"></a> [deletion\_protection](#input\_deletion\_protection) | Whether the Aurora cluster can be deleted. Set per environment in the profile vars; see the README's rebuild steps. | `bool` | `true` | no |
| <a name="input_environment"></a> [environment](#input\_environment) | The environment name, defined in environments vars. | `string` | n/a | yes |
| <a name="input_hashicorp_vault_password"></a> [hashicorp\_vault\_password](#input\_hashicorp\_vault\_password) | The password used when retrieving configuration from Hashicorp Vault | `string` | n/a | yes |
| <a name="input_hashicorp_vault_username"></a> [hashicorp\_vault\_username](#input\_hashicorp\_vault\_username) | The username used when retrieving configuration from Hashicorp Vault | `string` | n/a | yes |
| <a name="input_instances"></a> [instances](#input\_instances) | Map of instance configurations for the Aurora cluster | `map(object({}))` | <pre>{<br/>  "primary": {}<br/>}</pre> | no |
| <a name="input_release_bucket_name"></a> [release\_bucket\_name](#input\_release\_bucket\_name) | The S3 bucket holding the db-bootstrap Lambda release artefact | `string` | n/a | yes |
| <a name="input_upload_enabled"></a> [upload\_enabled](#input\_upload\_enabled) | Whether to write the acquisition Upload Lambda's credentials parameter and let its role read it through the SSM endpoint. Needs upload\_username and upload\_password in Vault; set true when the Upload Lambda is released | `bool` | `false` | no |
| <a name="input_upload_function_name"></a> [upload\_function\_name](#input\_upload\_function\_name) | function\_name of the acquisition Upload Lambda (terraform/groups/acquisition); its role may read the upload parameter through the SSM endpoint | `string` | `"address-lookup-upload"` | no |

## Outputs

| Name | Description |
|------|-------------|
| <a name="output_cluster_endpoint"></a> [cluster\_endpoint](#output\_cluster\_endpoint) | Writer endpoint for the Aurora PostgreSQL cluster |
| <a name="output_cluster_id"></a> [cluster\_id](#output\_cluster\_id) | Identifier of the Aurora PostgreSQL cluster |
| <a name="output_database_name"></a> [database\_name](#output\_database\_name) | Name of the application database |
| <a name="output_database_port"></a> [database\_port](#output\_database\_port) | Port the Aurora PostgreSQL cluster listens on |
| <a name="output_db_bootstrap_function_name"></a> [db\_bootstrap\_function\_name](#output\_db\_bootstrap\_function\_name) | The db-bootstrap Lambda; invoke with {"command":"verify"} to re-check the database |
| <a name="output_db_bootstrap_result"></a> [db\_bootstrap\_result](#output\_db\_bootstrap\_result) | The last bootstrap's verification report (PostGIS and aws\_s3 versions, owner, database state, TLS checks) |
| <a name="output_master_credentials_parameter_name"></a> [master\_credentials\_parameter\_name](#output\_master\_credentials\_parameter\_name) | SecureString with the master credentials; read only by the db-bootstrap Lambda |
| <a name="output_reader_endpoint"></a> [reader\_endpoint](#output\_reader\_endpoint) | Reader endpoint for the Aurora PostgreSQL cluster |
| <a name="output_s3_import_role_arn"></a> [s3\_import\_role\_arn](#output\_s3\_import\_role\_arn) | The s3Import role associated with the cluster; reads landing/ in the acquisition bucket |
| <a name="output_schema_owner_credentials_parameter_name"></a> [schema\_owner\_credentials\_parameter\_name](#output\_schema\_owner\_credentials\_parameter\_name) | SecureString with the schema owner's username, password and jdbcUrl; read by the db-bootstrap and db-operation Lambdas |
| <a name="output_security_group_id"></a> [security\_group\_id](#output\_security\_group\_id) | The Aurora cluster's security group |
| <a name="output_ssm_endpoint_dns_name"></a> [ssm\_endpoint\_dns\_name](#output\_ssm\_endpoint\_dns\_name) | DNS name of the SSM interface endpoint (AWS\_ENDPOINT\_URL\_SSM) |
| <a name="output_ssm_endpoint_id"></a> [ssm\_endpoint\_id](#output\_ssm\_endpoint\_id) | The SSM interface endpoint used by the migration Lambdas (private DNS off) |
| <a name="output_ssm_endpoint_security_group_id"></a> [ssm\_endpoint\_security\_group\_id](#output\_ssm\_endpoint\_security\_group\_id) | The SSM endpoint's security group; terraform/groups/db-operation adds its ingress rule to it |
<!-- END_TF_DOCS -->
