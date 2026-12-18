# The network interface actions a Lambda function in a VPC needs, as an inline
# policy on its role. Shared by the db-operation, aurora (db-bootstrap) and
# acquisition (Upload) groups, as data-reconciliation shares terraform/groups/module-iam.
#
# EC2 does not support resource-level permissions for these actions, so AWS
# requires Resource "*" (docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html).
# The Deny stops the function's own code from using them, as AWS recommends:
# AWS sets lambda:SourceFunctionArn only on calls made with the function's
# credentials, not on Lambda's own network interface calls.

terraform {
  required_version = ">= 1.3, < 2.0"

  required_providers {
    aws = {
      source = "hashicorp/aws"
    }
  }
}

locals {
  network_interface_actions = [
    "ec2:CreateNetworkInterface",
    "ec2:DescribeNetworkInterfaces",
    "ec2:DescribeSubnets",
    "ec2:DeleteNetworkInterface",
    "ec2:AssignPrivateIpAddresses",
    "ec2:UnassignPrivateIpAddresses",
  ]
}

#trivy:ignore:AVD-AWS-0057
data "aws_iam_policy_document" "vpc_access" {
  statement {
    sid       = "LambdaManagesNetworkInterfaces"
    effect    = "Allow"
    actions   = local.network_interface_actions
    resources = ["*"]
  }

  statement {
    sid       = "DenyNetworkInterfacesToFunctionCode"
    effect    = "Deny"
    actions   = concat(local.network_interface_actions, ["ec2:DetachNetworkInterface"])
    resources = ["*"]

    condition {
      test     = "ArnEquals"
      variable = "lambda:SourceFunctionArn"
      values   = [var.function_arn]
    }
  }
}

resource "aws_iam_role_policy" "vpc_access" {
  name   = var.policy_name
  role   = var.role_name
  policy = data.aws_iam_policy_document.vpc_access.json
}
