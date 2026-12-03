# The API task reads the address-lookup Aurora cluster. The cluster's security
# group belongs to terraform/groups/aurora; this group adds only the API's own
# ingress rule. The task's security group already allows all egress.
resource "aws_vpc_security_group_ingress_rule" "aurora_from_api" {
  security_group_id = data.aws_security_group.aurora.id
  description       = "address-lookup-api ECS service"

  referenced_security_group_id = module.ecs-service.fargate_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = local.database_port
  to_port                      = local.database_port
}
