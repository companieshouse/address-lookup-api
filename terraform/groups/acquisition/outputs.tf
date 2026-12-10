output "lambda_function_names" {
  description = "The deployed acquisition functions; the schedules and the Supply pipeline invoke these"
  value       = local.lambda_names
}

output "lambda_function_arns" {
  description = "The deployed functions' ARNs"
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

output "cursor_keys" {
  description = "Each function's package cursor in Control (control/cursors/<package>.json). Download writes it; the others only read it"
  value       = local.cursor_keys
}

output "schedule_group_name" {
  description = "The schedules' group; the daily-updates and monthly-updates pipelines turn its schedules on and off"
  value       = aws_scheduler_schedule_group.acquisition.name
}

output "schedule_names" {
  description = "Each function's schedule, created DISABLED"
  value       = { for key, schedule in aws_scheduler_schedule.acquisition : key => schedule.name }
}
