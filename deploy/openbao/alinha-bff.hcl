# Least-privilege policy for the BFF: read its own secret (the Keycloak client secret), nothing else.
# Also loaded by the OpenBao tests, so they run with exactly this policy.
path "secret/data/alinha/bff" { capabilities = ["read"] }
# Spring Cloud Vault also reads alinha/bff/<profile> for each active profile; fail-fast turns a 403 there into a startup failure.
path "secret/data/alinha/bff/*" { capabilities = ["read"] }
