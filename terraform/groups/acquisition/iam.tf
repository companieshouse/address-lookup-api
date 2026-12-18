# One least-privilege policy per function. Each is scoped to the acquisition
# bucket, its own package's cursors in Control, its own package under its feed in
# Landing, its own log group, its own parameter or secret and the environment
# KMS key. No s3:* and no Resource "*" (Upload's network interface actions in
# vpc_access below are the one exception).
#
# Landing paths are <landing>/<feed>/<package>/<version>/..., so the packages,
# manifests and unpacked CSVs all sit under the function's own
# package prefix. Only the cursors live in Control.

locals {
  s3_via_service             = "s3.${var.aws_region}.amazonaws.com"
  ssm_via_service            = "ssm.${var.aws_region}.amazonaws.com"
  secretsmanager_via_service = "secretsmanager.${var.aws_region}.amazonaws.com"

  log_group_arns = {
    for key, name in local.lambda_names :
    key => "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${name}"
  }

  # Object actions each kind of function may take on its package prefix. The
  # bucket is versioned and the code reads objects and GuardDuty tags by
  # versionId, which needs the *Version actions. Download tags its ZIPs
  # retention=download when it creates the upload, which needs s3:PutObjectTagging.
  feed_actions = {
    download   = ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject", "s3:PutObjectTagging", "s3:AbortMultipartUpload"]
    extraction = ["s3:GetObject", "s3:GetObjectVersion", "s3:GetObjectTagging", "s3:GetObjectVersionTagging", "s3:PutObject", "s3:AbortMultipartUpload"]
    upload     = ["s3:GetObject", "s3:GetObjectVersion", "s3:GetObjectTagging", "s3:GetObjectVersionTagging"]
  }

  # Download and Extraction read and write their cursors (local.cursor_keys).
  cursor_actions = ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject"]

  os_api_key_reference_arn = "${local.parameter_arn_prefix}/aws/reference/secretsmanager/${local.os_api_key_secret_name}"
}

data "aws_iam_policy_document" "acquisition" {
  for_each = local.functions

  statement {
    sid       = "ListOwnPrefixes"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [local.bucket_arn]

    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = concat(local.cursor_keys[each.key], ["${local.feed_prefixes[each.key]}*"])
    }
  }

  dynamic "statement" {
    for_each = length(local.cursor_keys[each.key]) > 0 ? [each.key] : []

    content {
      sid       = "OwnPackageCursors"
      effect    = "Allow"
      actions   = local.cursor_actions
      resources = [for cursor_key in local.cursor_keys[each.key] : "${local.bucket_arn}/${cursor_key}"]
    }
  }

  statement {
    sid       = "OwnPackageObjects"
    effect    = "Allow"
    actions   = local.feed_actions[each.value.kind]
    resources = ["${local.bucket_arn}/${local.feed_prefixes[each.key]}*"]
  }

  statement {
    sid       = "BucketKeyThroughS3"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [data.aws_kms_key.environment.arn]

    condition {
      test     = "StringEquals"
      variable = "kms:ViaService"
      values   = [local.s3_via_service]
    }
  }

  statement {
    sid       = "WriteOwnLogs"
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${local.log_group_arns[each.key]}:*"]
  }

  # Download reads the OS API key through the Parameter Store reference to the
  # secret (ALS-142).
  dynamic "statement" {
    for_each = each.value.kind == "download" ? [each.key] : []

    content {
      sid       = "ReadOsApiKeyReference"
      effect    = "Allow"
      actions   = ["ssm:GetParameter"]
      resources = [local.os_api_key_reference_arn]
    }
  }

  dynamic "statement" {
    for_each = each.value.kind == "download" ? [each.key] : []

    content {
      sid       = "ReadOsApiKey"
      effect    = "Allow"
      actions   = ["secretsmanager:GetSecretValue"]
      resources = [data.aws_secretsmanager_secret.os_api_key[0].arn]
    }
  }

  dynamic "statement" {
    for_each = each.value.kind == "download" ? data.aws_kms_key.os_api_key : []

    content {
      sid       = "DecryptOsApiKey"
      effect    = "Allow"
      actions   = ["kms:Decrypt"]
      resources = [statement.value.arn]

      condition {
        test     = "StringEquals"
        variable = "kms:ViaService"
        values   = [local.secretsmanager_via_service]
      }
    }
  }

  dynamic "statement" {
    for_each = each.value.kind == "upload" ? [each.key] : []

    content {
      sid       = "ReadOwnParameter"
      effect    = "Allow"
      actions   = ["ssm:GetParameter"]
      resources = [local.upload_credentials_parameter_arn]
    }
  }

  dynamic "statement" {
    for_each = each.value.kind == "upload" ? [each.key] : []

    content {
      sid       = "DecryptOwnParameter"
      effect    = "Allow"
      actions   = ["kms:Decrypt"]
      resources = [data.aws_kms_key.environment.arn]

      condition {
        test     = "StringEquals"
        variable = "kms:ViaService"
        values   = [local.ssm_via_service]
      }
    }
  }
}

# A function in a VPC needs these EC2 actions so that the Lambda service can
# manage its network interfaces. AWS requires them on Resource "*"
# (docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html). The Deny stops
# the function's own code from using them (lambda:SourceFunctionArn is set only
# on calls made by the code), as AWS recommends. This is the only Resource "*".
locals {
  vpc_network_interface_actions = [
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
  count = local.upload_enabled ? 1 : 0

  statement {
    sid       = "LambdaManagesNetworkInterfaces"
    effect    = "Allow"
    actions   = local.vpc_network_interface_actions
    resources = ["*"]
  }

  statement {
    sid       = "DenyNetworkInterfacesToFunctionCode"
    effect    = "Deny"
    actions   = concat(local.vpc_network_interface_actions, ["ec2:DetachNetworkInterface"])
    resources = ["*"]

    condition {
      test     = "ArnEquals"
      variable = "lambda:SourceFunctionArn"
      values   = ["arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${local.lambda_names.upload}"]
    }
  }
}

data "aws_iam_policy_document" "lambda_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["lambda.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}
