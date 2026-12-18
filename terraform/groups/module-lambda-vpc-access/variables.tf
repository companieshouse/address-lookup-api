variable "policy_name" {
  type        = string
  description = "The name of the inline policy, for example <function name>-vpc-access"
}

variable "role_name" {
  type        = string
  description = "The name of the function's execution role"
}

variable "function_arn" {
  type        = string
  description = "The function's ARN. Calls made by the function's own code with this source ARN are denied"
}
