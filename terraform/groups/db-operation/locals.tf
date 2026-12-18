locals {
  stack_name            = "common-services"
  database_service_name = "address-rds"
  database_port         = data.aws_rds_cluster.aurora.port

  # Named <function_name>-<environment>, as terraform-modules aws/lambda named it.
  function_name = "address-lookup-db-operation"
  lambda_name   = "${local.function_name}-${var.environment}"
  lambda_arn    = "arn:aws:lambda:${var.aws_region}:${data.aws_caller_identity.current.account_id}:function:${local.lambda_name}"

  # The tags terraform-modules aws/lambda set, so moving off the module changes no tags.
  lambda_tags = merge({
    FunctionName       = local.function_name
    Environment        = var.environment
    ManagedByTerraform = "true"
  }, module.iac_tags.tags, module.owner_tags.tags)

  # Lambda creates and deletes the function's network interfaces with the
  # execution role. EC2 does not support resource-level permissions for these
  # actions, so they need Resource "*" (data.tf limits them to Lambda itself).
  vpc_network_interface_actions = [
    "ec2:CreateNetworkInterface",
    "ec2:DescribeNetworkInterfaces",
    "ec2:DescribeSubnets",
    "ec2:DeleteNetworkInterface",
    "ec2:AssignPrivateIpAddresses",
    "ec2:UnassignPrivateIpAddresses",
  ]

  stack_secrets_path    = "applications/${var.aws_profile}/${var.environment}/${local.stack_name}-stack"
  database_secrets_path = "${local.stack_secrets_path}/${local.database_service_name}"
  stack_secrets         = data.vault_generic_secret.stack_secrets.data
  database_secrets      = data.vault_generic_secret.database_secrets.data

  vpc_name            = local.stack_secrets["vpc_name"]
  data_subnet_pattern = local.database_secrets["data_subnet_pattern"]

  # The acquisition bucket is named by terraform/groups/s3. The FULL load commands read only the
  # monthly packages under landing/monthly_full/ (the FULL is one version of a monthly package, any
  # package ID); nothing under landing/daily_cou/ or other feeds.
  landing_bucket_name      = "address-lookup-${var.environment}-acquisition"
  landing_full_load_prefix = "landing/monthly_full/"

  parameters_kms_alias = "alias/${var.aws_profile}/environment-services-kms"

  alarm_topic_name = coalesce(var.alarm_topic_name, "${local.stack_name}-${var.environment}-cloudwatch-alarms-notify-topic")

  # Written by terraform/groups/aurora from Vault (aws/parameter-store names it
  # /<name_prefix>/<key>), as {"username","password","jdbcUrl"} with a
  # sslmode=require jdbcUrl on the writer endpoint.
  credentials_parameter_name = "/address-lookup/${var.environment}/db/schema-owner"
  credentials_parameter_arn  = "arn:aws:ssm:${var.aws_region}:${data.aws_caller_identity.current.account_id}:parameter${local.credentials_parameter_name}"

  # terraform/groups/aurora names the endpoint address-lookup-<env>-ssm and its
  # security group address-lookup-<env>-ssm-endpoint.
  ssm_endpoint_name = "address-lookup-${var.environment}-ssm"
  ssm_endpoint_url  = "https://${data.aws_vpc_endpoint.ssm.dns_entry[0].dns_name}"

  # UDP and TCP 53 to each of the VPC's DHCP resolvers (network.tf). AmazonProvidedDNS needs no rule.
  dns_servers = [for server in data.aws_vpc_dhcp_options.vpc.domain_name_servers : server if server != "AmazonProvidedDNS"]
  dns_egress = {
    for pair in setproduct(local.dns_servers, ["udp", "tcp"]) :
    "${pair[1]}-${pair[0]}" => { cidr_ipv4 = "${pair[0]}/32", ip_protocol = pair[1] }
  }
}
