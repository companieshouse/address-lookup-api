output "lambda_function_names" {
  description = "The deployed acquisition functions; schedules and the Supply pipeline invoke these"
  value       = local.lambda_names
}

output "lambda_function_arns" {
  description = "The deployed functions' ARNs, for the schedule tickets' targets"
  value = merge(
    { for key, function in aws_lambda_function.unattached : key => function.arn },
    { for upload in module.upload : "upload" => upload.lambda_function_arn },
  )
}

output "lambda_role_names" {
  description = "The deployed functions' execution roles, for later tickets that add workload permissions"
  value = merge(
    { for key, role in aws_iam_role.unattached : key => role.name },
    { for upload in module.upload : "upload" => upload.lambda_role_name },
  )
}

output "upload_security_group_id" {
  description = "The Upload function's security group, or null until Upload is deployed; Aurora admits it on the database port"
  value       = one(module.upload[*].security_group_id)
}

output "cursor_prefix" {
  description = "The cursors' prefix in Control; each function may write only its own cursor objects under it"
  value       = local.cursor_prefix
}
