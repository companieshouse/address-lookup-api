# One schedule per function (LLD: address-lookup-deploy-lambdas). Each is created
# DISABLED. The address-lookup-daily-updates (COU: Download, Extraction, Upload)
# and address-lookup-monthly-updates (monthly: Download, Extraction) pipelines
# set the cursor and turn them on and off, so Terraform ignores their state
# after creation: an apply never turns a running feed off or on.

resource "aws_scheduler_schedule_group" "acquisition" {
  name = "address-lookup-${var.environment}-acquisition"

  tags = local.tags
}

resource "aws_scheduler_schedule" "acquisition" {
  for_each = local.functions

  name       = local.lambda_names[each.key]
  group_name = aws_scheduler_schedule_group.acquisition.name

  schedule_expression = var.schedule_expression
  state               = "DISABLED"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = each.value.kind == "upload" ? module.upload[0].lambda_function_arn : aws_lambda_function.unattached[each.key].arn
    role_arn = aws_iam_role.scheduler.arn

    # The function reads its feed and package from its environment; a
    # scheduled run takes the next version after the cursor.
    input = jsonencode({})

    # No retry: the next scheduled run resumes from the cursor.
    retry_policy {
      maximum_retry_attempts = 0
    }
  }

  lifecycle {
    ignore_changes = [state]
  }
}

resource "aws_iam_role" "scheduler" {
  name               = "address-lookup-${var.environment}-acquisition-scheduler"
  assume_role_policy = data.aws_iam_policy_document.scheduler_assume_role.json

  tags = local.tags
}

resource "aws_iam_role_policy" "scheduler" {
  name   = "address-lookup-${var.environment}-acquisition-scheduler"
  role   = aws_iam_role.scheduler.id
  policy = data.aws_iam_policy_document.scheduler.json
}

data "aws_iam_policy_document" "scheduler_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["scheduler.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}

# The schedules may invoke only this group's functions.
data "aws_iam_policy_document" "scheduler" {
  statement {
    sid     = "InvokeAcquisitionFunctions"
    effect  = "Allow"
    actions = ["lambda:InvokeFunction"]
    resources = concat(
      [for function in aws_lambda_function.unattached : function.arn],
      module.upload[*].lambda_function_arn,
    )
  }
}
