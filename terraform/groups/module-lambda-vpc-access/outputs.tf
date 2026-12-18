output "policy_name" {
  value       = aws_iam_role_policy.vpc_access.name
  description = "The name of the inline policy"
}
