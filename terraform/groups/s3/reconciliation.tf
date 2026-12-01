resource "aws_cloudwatch_event_rule" "reconciliation" {
  for_each = var.reconciliation_lambda_arns

  name                = "${local.bucket_prefix}-${each.key}-reconciliation"
  description         = "Periodically reconcile landing/ objects using their GuardDuty scan tags"
  schedule_expression = var.reconciliation_schedule
  tags                = merge(module.iac_tags.tags, module.owner_tags.tags)
}

resource "aws_cloudwatch_event_target" "reconciliation" {
  for_each = var.reconciliation_lambda_arns

  rule = aws_cloudwatch_event_rule.reconciliation[each.key].name
  arn  = each.value
}

resource "aws_lambda_permission" "reconciliation" {
  for_each = var.reconciliation_lambda_arns

  statement_id  = "AllowScheduledReconciliation"
  action        = "lambda:InvokeFunction"
  function_name = each.value
  principal     = "events.amazonaws.com"
  source_arn    = aws_cloudwatch_event_rule.reconciliation[each.key].arn
}
