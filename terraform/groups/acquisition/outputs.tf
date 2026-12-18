output "lambda_function_names" {
  description = "The deployed acquisition functions; the Supply pipeline invokes these"
  value       = local.lambda_names
}

output "lambda_function_arns" {
  description = "The deployed functions' ARNs"
  value = merge(
    { for key, function in aws_lambda_function.download_extraction : key => function.arn },
    { for upload in aws_lambda_function.upload : "upload" => upload.arn },
  )
}

output "lambda_role_names" {
  description = "The deployed functions' execution roles, for later tickets that add workload permissions"
  value = merge(
    { for key, role in aws_iam_role.download_extraction : key => role.name },
    { for upload in aws_iam_role.upload : "upload" => upload.name },
  )
}

output "upload_security_group_id" {
  description = "The Upload function's security group, or null until Upload is deployed; Aurora admits it on the database port"
  value       = one(aws_security_group.upload[*].id)
}

output "cursor_keys" {
  description = "Each function's cursors in Control: Download <package>.json and <package>.extraction.json, Extraction <package>.extraction.json, Upload none"
  value       = local.cursor_keys
}
