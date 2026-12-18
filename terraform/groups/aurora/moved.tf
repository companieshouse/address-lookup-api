# db-bootstrap moved off terraform-modules aws/lambda without recreating anything. The module's
# managed policies and their attachments (logs and ssm:GetParameters on "*", the additional policy
# and AWSLambdaVPCAccessExecutionRole) are destroyed; the inline policies in db-bootstrap.tf
# replace them.
moved {
  from = module.db_bootstrap.aws_lambda_function.lambda
  to   = aws_lambda_function.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_lambda_function_event_invoke_config.lambda[0]
  to   = aws_lambda_function_event_invoke_config.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_iam_role.lambda_execution
  to   = aws_iam_role.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_security_group.lambda_sg
  to   = aws_security_group.db_bootstrap
}

moved {
  from = module.db_bootstrap.aws_cloudwatch_log_group.lambda
  to   = aws_cloudwatch_log_group.db_bootstrap
}
