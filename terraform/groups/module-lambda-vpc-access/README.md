# module-lambda-vpc-access

The inline policy a Lambda function in a VPC needs, so that the Lambda service
can manage its network interfaces. AWS requires these EC2 actions on
`Resource "*"`. A Deny with `lambda:SourceFunctionArn` stops the function's own
code from using them.

Used by the aurora (db-bootstrap), db-operation and acquisition (Upload) groups
with `source = "../module-lambda-vpc-access"`, as data-reconciliation uses
`../module-iam`.

<!-- BEGIN_TF_DOCS -->
## Requirements

| Name | Version |
|------|---------|
| <a name="requirement_terraform"></a> [terraform](#requirement\_terraform) | >= 1.3, < 2.0 |

## Providers

| Name | Version |
|------|---------|
| <a name="provider_aws"></a> [aws](#provider\_aws) | n/a |

## Modules

No modules.

## Resources

| Name | Type |
|------|------|
| [aws_iam_role_policy.vpc_access](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/resources/iam_role_policy) | resource |
| [aws_iam_policy_document.vpc_access](https://registry.terraform.io/providers/hashicorp/aws/latest/docs/data-sources/iam_policy_document) | data source |

## Inputs

| Name | Description | Type | Default | Required |
|------|-------------|------|---------|:--------:|
| <a name="input_function_arn"></a> [function\_arn](#input\_function\_arn) | The function's ARN. Calls made by the function's own code with this source ARN are denied | `string` | n/a | yes |
| <a name="input_policy_name"></a> [policy\_name](#input\_policy\_name) | The name of the inline policy, for example <function name>-vpc-access | `string` | n/a | yes |
| <a name="input_role_name"></a> [role\_name](#input\_role\_name) | The name of the function's execution role | `string` | n/a | yes |

## Outputs

| Name | Description |
|------|-------------|
| <a name="output_policy_name"></a> [policy\_name](#output\_policy\_name) | The name of the inline policy |
<!-- END_TF_DOCS -->
