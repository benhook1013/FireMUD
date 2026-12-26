#!/usr/bin/env python3
"""Regression tests for authorization route matrix validation."""

from __future__ import annotations

import copy
import datetime
import importlib.util
import tempfile
import unittest
from collections import defaultdict
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "dev-tools/validation/check-authz-route-matrix.py"
MATRIX = ROOT / "design/architecture/system-architecture-authz-route-matrix.yaml"
EXPECTED_FIRST_INVOICE_LIVE_CHECKS = {
    "issuer_generation",
    "account_generation",
    "current_subscription_owner",
}
EXPECTED_FIRST_INVOICE_ROUTES = (
    "GET /billing/hosting/subscriptions/{subscriptionId}/first-invoice",
    (
        "POST /billing/hosting/subscriptions/{subscriptionId}/first-invoice/"
        "reauthenticate"
    ),
    "POST /billing/hosting/subscriptions/{subscriptionId}/first-invoice/confirm",
    "POST /billing/hosting/subscriptions/{subscriptionId}/first-invoice/renew",
)


def load_validator():
    spec = importlib.util.spec_from_file_location(
        "authz_route_matrix_validator", SCRIPT
    )
    if spec is None or spec.loader is None:
        raise AssertionError("could not load authz route matrix validator")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class RouteCardinalityError(AssertionError):
    def __init__(self, service: str, route_name: str, match_count: int):
        super().__init__(
            f"expected exactly one {service} {route_name} route, found {match_count}"
        )


def grouped_routes(document, service):
    routes = defaultdict(list)
    for route in document["routes"]:
        if route.get("service") == service:
            routes[route["route"]].append(route)
    return routes


def route_for(document, service, route_name):
    matches = [
        route
        for route in document["routes"]
        if route.get("service") == service and route.get("route") == route_name
    ]
    if len(matches) != 1:
        raise RouteCardinalityError(service, route_name, len(matches))
    return matches[0]


def export_route_for(document, action_family, account_state="active"):
    matches = [
        route
        for route in document["routes"]
        if route.get("classification") == "account_scoped"
        and route.get("action_family") == action_family
        and route.get("applicability", {}).get("account_state") == account_state
    ]
    if len(matches) != 1:
        raise RouteCardinalityError(
            "account-service", f"{account_state} {action_family} export", len(matches)
        )
    return matches[0]


def route_index(document, route):
    for index, candidate in enumerate(document["routes"]):
        if candidate is route:
            return index
    raise AssertionError("route is not present in document")


def validate_document(validator, document):
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "matrix.yaml"
        path.write_text(
            validator.yaml.safe_dump(document, sort_keys=False),
            encoding="utf-8",
        )
        return validator.validate(path)


def websocket_route(document, connection_mode):
    matches = [
        route
        for route in document["routes"]
        if route.get("service") == "spring-cloud-gateway"
        and route.get("route") == "/ws/game/**"
        and {"connection_mode": connection_mode}
        in route.get("applicability", {}).get("all_of", [])
    ]
    if len(matches) != 1:
        raise AssertionError(
            f"expected exactly one /ws/game/** {connection_mode} route, found {len(matches)}"
        )
    return matches[0]


def configure_multi_profile_route(document):
    route = route_for(document, "game-session-service", "ToggleFeatureFlag")
    base_profile = next(
        profile
        for profile in document["token_profiles"]
        if profile["profile"] == "control-ui"
    )
    second_profile = {
        **base_profile,
        "profile": "control-ui-secondary",
        "audience": "control-ui-secondary",
    }
    document["token_profiles"].append(second_profile)
    profile_names = [base_profile["profile"], second_profile["profile"]]
    route["accepted_token_profiles"] = profile_names
    route["accepted_token_profile_audiences"] = {
        profile_name: next(
            profile["audience"]
            for profile in document["token_profiles"]
            if profile["profile"] == profile_name
        )
        for profile_name in profile_names
    }
    route["token_type"] = base_profile["type"]
    route["token_issuer"] = base_profile["issuer"]
    route.pop("token_audience", None)
    return route


class AuthzRouteMatrixValidationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.validator = load_validator()

    def test_current_matrix_passes(self):
        self.assertEqual([], self.validator.validate(MATRIX))

    def test_first_invoice_routes_require_current_owner_and_generations(self):
        self.assertEqual(EXPECTED_FIRST_INVOICE_ROUTES, self.validator.FIRST_INVOICE_ROUTES)
        self.assertEqual(
            EXPECTED_FIRST_INVOICE_LIVE_CHECKS,
            self.validator.FIRST_INVOICE_REQUIRED_LIVE_CHECKS,
        )
        for route_name in EXPECTED_FIRST_INVOICE_ROUTES:
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
                route = route_for(document, "account-service", route_name)
                self.assertEqual("target_not_currently_routable", route["route_status"])
                self.assertTrue(
                    (
                        EXPECTED_FIRST_INVOICE_LIVE_CHECKS
                        | {
                            "retained_first_invoice_binding"
                            if route_name.startswith("GET ")
                            else "exact_reserved_instrument"
                        }
                    ).issubset(route["required_live_checks"])
                )

    def test_first_invoice_live_checks_cannot_be_omitted_or_aliased(self):
        for route_name in EXPECTED_FIRST_INVOICE_ROUTES:
            required = EXPECTED_FIRST_INVOICE_LIVE_CHECKS | {
                "retained_first_invoice_binding" if route_name.startswith("GET ") else "exact_reserved_instrument"
            }
            for required_check in sorted(required):
                for substitute_alias in (False, True):
                    with self.subTest(route=route_name, check=required_check, alias=substitute_alias):
                        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
                        route = route_for(document, "account-service", route_name)
                        route["required_live_checks"].remove(required_check)
                        if substitute_alias:
                            route["required_live_checks"].append(
                                "binding_ownership"
                                if required_check == "current_subscription_owner"
                                else "explicit_per_subscription_binding"
                            )

                        errors = validate_document(self.validator, document)
                        self.assertIn(
                            f"account-service {route_name} is missing required first-invoice live checks: "
                            f"{[required_check]}",
                            errors,
                        )

    def test_first_invoice_post_routes_cannot_exchange_mutation_contracts(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        confirm_name, renew_name = EXPECTED_FIRST_INVOICE_ROUTES[2:4]
        confirm = route_for(document, "account-service", confirm_name)
        renew = route_for(document, "account-service", renew_name)
        confirm_contract, renew_contract = confirm["mutation_contract"], renew["mutation_contract"]
        confirm["mutation_contract"], renew["mutation_contract"] = renew_contract, confirm_contract
        errors = validate_document(self.validator, document)
        self.assertIn(
            f"account-service {confirm_name} must declare mutation_contract {confirm_contract}", errors
        )
        self.assertIn(
            f"account-service {renew_name} must declare mutation_contract {renew_contract}", errors
        )

    def test_first_invoice_routes_must_retain_bearer_profile_and_registry_state(self):
        for route_name in EXPECTED_FIRST_INVOICE_ROUTES:
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
                route = route_for(document, "account-service", route_name)
                for field in (
                    "accepted_token_profiles", "issued_token_state", "token_type", "token_issuer", "token_audience"
                ):
                    del route[field]
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"account-service {route_name} must declare accepted_token_profiles=['control-ui']", errors
                )
                self.assertIn(
                    f"account-service {route_name} must declare current_exact_active_control_ui_registry_record",
                    errors,
                )

    def test_first_invoice_read_binding_cannot_be_made_a_live_instrument_gate(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", EXPECTED_FIRST_INVOICE_ROUTES[0])
        route["required_live_checks"].append("exact_reserved_instrument")
        self.assertTrue(
            any("must use retained read binding" in error for error in validate_document(self.validator, document))
        )
        route["required_live_checks"].remove("exact_reserved_instrument")
        route["mutation_contract"] = "current_owner_exact_subscription_and_instrument"
        self.assertTrue(
            any("read-only exact invoice/reservation" in error for error in validate_document(self.validator, document))
        )

    def test_first_invoice_mutations_cannot_reuse_read_binding(self):
        for route_name in EXPECTED_FIRST_INVOICE_ROUTES[1:]:
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
                route = route_for(document, "account-service", route_name)
                route["required_live_checks"].append("retained_first_invoice_binding")
                self.assertTrue(
                    any(
                        "cannot substitute retained read binding" in error
                        for error in validate_document(self.validator, document)
                    )
                )

    def test_first_invoice_routes_require_account_scope_and_classification(self):
        for field, value in (("classification", "public"), ("scope", "public")):
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
                route_name = EXPECTED_FIRST_INVOICE_ROUTES[2]
                route_for(document, "account-service", route_name)[field] = value
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"account-service {route_name} must declare account scope and account_scoped classification",
                    errors,
                )

    def test_first_invoice_routes_must_bind_the_authenticated_current_billing_owner(self):
        for route_name in EXPECTED_FIRST_INVOICE_ROUTES:
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", route_name)
                self.assertEqual(
                    "authenticated_current_subscription_billing_owner", route["subject_binding"]
                )
                route["subject_binding"] = "explicit_target_account_id"

                self.assertIn(
                    f"account-service {route_name} must declare subject_binding "
                    "authenticated_current_subscription_billing_owner",
                    validate_document(self.validator, document),
                )

    def test_first_invoice_routes_cannot_be_promoted_while_held(self):
        for route_name in EXPECTED_FIRST_INVOICE_ROUTES:
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", route_name)
                route["route_status"] = "current_openapi_operator_surface"

                self.assertIn(
                    f"account-service {route_name} must remain target_not_currently_routable",
                    validate_document(self.validator, document),
                )

    def test_moderation_root_contract_declares_receiving_redemption_and_selector(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        contract = document["moderation_policy_intent_authorization"]
        self.assertEqual(
            "moderation-policy-intent-local-redemption",
            contract["coverage_identity"],
        )
        self.assertEqual(
            [
                "logging-admin-service/POST /moderation/actions",
                "logging-admin-service/ApplyModerationAction",
            ],
            contract["route_identities"],
        )
        self.assertEqual(
            {
                "receiving_boundary": "logging-admin-service",
                "exactly_once": True,
                "owner_redemption": "forbidden",
            },
            contract["redemption"],
        )
        self.assertEqual(
            {
                "contract": "account_issued_bounded_reference",
                "raw_reference_persistence": "forbidden_for_policy_intent",
                "fingerprint_field": "authorization_reference_fingerprint",
            },
            contract["authorization_reference"],
        )
        self.assertEqual(
            {
                "gameplay_ban": "tenant_restriction",
                "chat_mute": "tenant_restriction",
                "chat_ban": "tenant_restriction",
                "platform_access_ban": "platform_access_ban",
            },
            document["moderation_action_selector"]["mapping"],
        )
        self.assertEqual(
            ["account_security_lock", "ban", "account_ban", "account_security_ban"],
            document["moderation_action_selector"]["rejected_values"],
        )

    def test_moderation_root_contract_rejects_wrong_redemption_or_selector(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["moderation_policy_intent_authorization"]["redemption"][
            "owner_redemption"
        ] = "required"
        document["moderation_policy_intent_authorization"]["authorization_reference"][
            "contract"
        ] = "control_plane_request_id"
        document["operator_delegation"]["redeemed_by"] = (
            "owner_service_with_account_validation"
        )
        document["operator_mutation_support_gate"]["required_before_enablement"][-1] = (
            "account_issued_authorization_reference_issuance_and_owner_redemption"
        )
        document["moderation_action_selector"]["mapping"][
            "platform_access_ban"
        ] = "tenant_restriction"

        errors = validate_document(self.validator, document)

        self.assertTrue(
            any(
                "moderation policy-intent redemption must declare "
                "owner_redemption='forbidden'" in error
                for error in errors
            ),
            errors,
        )
        self.assertTrue(
            any(
                "moderation policy-intent authorization reference must use" in error
                for error in errors
            ),
            errors,
        )
        self.assertTrue(
            any(
                "moderation_action_selector.mapping must exactly map" in error
                for error in errors
            ),
            errors,
        )
        self.assertTrue(
            any(
                "operator mutation gate must require Account reference issuance"
                in error
                for error in errors
            ),
            errors,
        )
        self.assertTrue(
            any(
                "operator_delegation.redeemed_by must be" in error
                for error in errors
            ),
            errors,
        )

    def test_moderation_owner_coverage_requires_exact_category_owner_set(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        record = next(
            entry
            for entry in document["coverage_drift"]
            if entry.get("family") == "moderation-enforcement-owner-call"
            and entry.get("category") == "chat_ban"
        )
        record["target_owner"] = "account-service"

        errors = validate_document(self.validator, document)

        self.assertTrue(
            any(
                "moderation-enforcement-owner-call coverage must exactly map"
                in error
                for error in errors
            ),
            errors,
        )

    def test_moderation_action_categories_select_exact_authorization_branch(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
        ]
        self.assertEqual(2, len(routes))
        branches = {
            route["applicability"]["action_category"]: route for route in routes
        }
        self.assertEqual(
            {"tenant_restriction", "platform_access_ban"}, set(branches)
        )
        self.assertEqual(
            ["gameplay_ban", "chat_mute", "chat_ban"],
            branches["tenant_restriction"]["accepted_action_categories"],
        )
        self.assertEqual(
            ["platform_access_ban"],
            branches["platform_access_ban"]["accepted_action_categories"],
        )
        platform = branches["platform_access_ban"]
        self.assertEqual("account_scoped", platform["classification"])
        self.assertEqual("account", platform["scope"])
        self.assertEqual(["platformAdmin"], platform["roles"]["any_of"])
        self.assertEqual("explicit_target_account_id", platform["target_subject_binding"])
        self.assertFalse(platform["tenant_billing_authority_generation_applies"])
        self.assertFalse(platform["membership_authority_generation_applies"])
        self.assertNotIn("target_tenant_generation", platform["required_live_checks"])
        self.assertEqual(
            [
                "tenant_scope",
                "tenant_id",
                "target_tenant_generation",
                "membership_version_when_applicable",
            ],
            platform["forbidden_fields"],
        )

    def test_moderation_action_routes_require_exact_branch_cardinality(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["routes"] = [
            route
            for route in document["routes"]
            if not (
                route.get("service") == "logging-admin-service"
                and route.get("route") == "POST /moderation/actions"
                and route.get("applicability", {}).get("action_category")
                == "platform_access_ban"
            )
        ]

        errors = validate_document(self.validator, document)

        self.assertIn(
            "logging-admin-service POST /moderation/actions must declare exactly "
            "one tenant-restriction and one platform-access-ban action branch",
            errors,
        )

    def test_moderation_action_routes_reject_duplicate_branch_with_distinct_variant(
        self,
    ):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        tenant_route = next(
            route
            for route in document["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
            and route.get("applicability", {}).get("action_category")
            == "tenant_restriction"
        )
        duplicate = copy.deepcopy(tenant_route)
        duplicate["applicability"]["client_variant"] = "secondary"
        document["routes"].append(duplicate)

        errors = validate_document(self.validator, document)

        self.assertTrue(
            any(
                "duplicates moderation action branch 'tenant_restriction'" in error
                for error in errors
            ),
            errors,
        )

    def test_moderation_routes_bind_policy_intent_identity_and_distinct_owner_identity(
        self,
    ):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
        ]

        self.assertEqual(2, len(routes))
        for route in routes:
            with self.subTest(
                action_category=route["applicability"]["action_category"]
            ):
                self.assertIn("policy_intent_request_id", route["required_fields"])
                self.assertIn("control_plane_request_id", route["required_fields"])
                self.assertIn("mutation_digest", route["required_fields"])
                contract = route["idempotency_contract"]
                self.assertEqual("policy_intent_request_id", contract["key"])
                self.assertEqual("mutationDigest/v1", contract["digest"])
                self.assertEqual("mutation_digest", contract["digest_field"])
                self.assertEqual("correlation_only", contract["control_plane_request_id"])
                self.assertEqual(
                    "distinct_future_owner_command_identity",
                    contract["owner_enforcement_request_id"],
                )

    def test_moderation_action_routes_enforce_fields_and_idempotency_contract(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = {
            route["applicability"]["action_category"]: route
            for route in document["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
        }
        for action_category, route in routes.items():
            with self.subTest(action_category=action_category):
                self.assertEqual(
                    self.validator.MODERATION_ACTION_REQUIRED_FIELDS[action_category],
                    set(route["required_fields"]),
                )
                for field, expected in self.validator.MODERATION_ACTION_IDEMPOTENCY_CONTRACT.items():
                    self.assertEqual(expected, route["idempotency_contract"][field])

    def test_moderation_action_routes_reject_missing_identity_and_platform_tenant_fields(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "tenant policy identity",
                "tenant_restriction",
                lambda route: route["required_fields"].remove(
                    "policy_intent_request_id"
                ),
                "required_fields must exactly match the 'tenant_restriction' moderation action contract",
            ),
            (
                "platform policy identity",
                "platform_access_ban",
                lambda route: route["required_fields"].remove(
                    "policy_intent_request_id"
                ),
                "required_fields must exactly match the 'platform_access_ban' moderation action contract",
            ),
            (
                "duplicate platform policy identity",
                "platform_access_ban",
                lambda route: route["required_fields"].append(
                    "policy_intent_request_id"
                ),
                "required_fields must exactly match the 'platform_access_ban' moderation action contract",
            ),
            (
                "non-string tenant field",
                "tenant_restriction",
                lambda route: route["required_fields"].append(1),
                "required_fields must exactly match the 'tenant_restriction' moderation action contract",
            ),
            (
                "platform required tenant id",
                "platform_access_ban",
                lambda route: route["required_fields"].append("tenant_id"),
                "platform_access_ban branch must forbid tenant identity/scope/generation fields",
            ),
            (
                "platform declared tenant scope",
                "platform_access_ban",
                lambda route: route.__setitem__("tenant_scope", "tenant"),
                "platform_access_ban branch must forbid tenant identity/scope/generation fields",
            ),
            (
                "platform target tenant generation",
                "platform_access_ban",
                lambda route: route["required_live_checks"].append(
                    "target_tenant_generation"
                ),
                "platform_access_ban branch must forbid tenant identity/scope/generation fields",
            ),
            (
                "platform membership evidence",
                "platform_access_ban",
                lambda route: route["required_fields"].append(
                    "membership_version_when_applicable"
                ),
                "platform_access_ban branch must forbid tenant identity/scope/generation fields",
            ),
            (
                "platform forbidden membership evidence declaration",
                "platform_access_ban",
                lambda route: route["forbidden_fields"].remove(
                    "membership_version_when_applicable"
                ),
                "platform_access_ban forbidden_fields must exactly match",
            ),
        )
        for mutation_name, action_category, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = next(
                    route
                    for route in document["routes"]
                    if route.get("service") == "logging-admin-service"
                    and route.get("route") == "POST /moderation/actions"
                    and route.get("applicability", {}).get("action_category")
                    == action_category
                )
                mutate(route)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_moderation_action_routes_reject_idempotency_identity_aliasing(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            ("key", "key", "control_plane_request_id"),
            ("digest field", "digest_field", "control_plane_request_id"),
            (
                "exact retry omitted",
                "exact_retry",
                None,
            ),
            (
                "changed digest",
                "changed_digest",
                "PERMISSION_DENIED",
            ),
            (
                "changed request id omitted",
                "changed_request_id",
                None,
            ),
            ("correlation", "control_plane_request_id", "mutation_identity"),
            (
                "owner identity",
                "owner_enforcement_request_id",
                "policy_intent_request_id",
            ),
        )
        for mutation_name, field, value in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = next(
                    route
                    for route in document["routes"]
                    if route.get("service") == "logging-admin-service"
                    and route.get("route") == "POST /moderation/actions"
                    and route.get("applicability", {}).get("action_category")
                    == "tenant_restriction"
                )
                if value is None:
                    route["idempotency_contract"].pop(field)
                else:
                    route["idempotency_contract"][field] = value
                errors = validate_document(self.validator, document)
                expected = self.validator.MODERATION_ACTION_IDEMPOTENCY_CONTRACT[field]
                self.assertTrue(
                    any(
                        f"idempotency_contract.{field} must be {expected!r}" in error
                        for error in errors
                    ),
                    errors,
                )

    def test_platform_moderation_branch_rejects_tenant_authority_regressions(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "classification",
                lambda route: route.__setitem__("classification", "tenant_regular"),
                "platform_access_ban branch must use classification account_scoped",
            ),
            (
                "scope",
                lambda route: route.__setitem__("scope", "tenant"),
                "platform_access_ban branch must use scope=account",
            ),
            (
                "route status",
                lambda route: route.__setitem__(
                    "route_status", "current_openapi_operator_surface"
                ),
                (
                    "platform_access_ban branch must declare route_status "
                    "target_not_currently_routable"
                ),
            ),
            (
                "global platform admin membership",
                lambda route: route.__setitem__(
                    "global_platform_admin_membership_required", True
                ),
                (
                    "platform_access_ban branch must set "
                    "global_platform_admin_membership_required=false"
                ),
            ),
            (
                "tenant billing generation",
                lambda route: route.__setitem__(
                    "tenant_billing_authority_generation_applies", True
                ),
                "platform_access_ban branch must disable tenant billing authority generation",
            ),
            (
                "membership generation",
                lambda route: route.__setitem__(
                    "membership_authority_generation_applies", True
                ),
                "platform_access_ban branch must disable membership authority generation",
            ),
            (
                "target tenant generation check",
                lambda route: route["required_live_checks"].append(
                    "target_tenant_generation"
                ),
                "platform_access_ban branch must not require tenant or membership checks",
            ),
            (
                "tenant role",
                lambda route: route.__setitem__(
                    "roles", {"any_of": ["moderator", "platformAdmin"]}
                ),
                "platform_access_ban branch must authorize only platformAdmin",
            ),
            (
                "operator authorization branches",
                lambda route: route.__setitem__(
                    "operator_authorization_branches",
                    [
                        {
                            "branch": "tenant_role",
                            "required_live_checks": [
                                "membership_when_tenant_role",
                                "membership_generation",
                                "tenant_generation",
                            ],
                        },
                        {
                            "branch": "platformAdmin_global",
                            "required_live_checks": [
                                "current_operator_roles",
                                "current_global_role",
                                "role_appropriate_assurance",
                                "target_tenant_generation",
                            ],
                        },
                    ],
                ),
                "platform_access_ban branch must not declare operator_authorization_branches",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                platform = next(
                    route
                    for route in document["routes"]
                    if route.get("service") == "logging-admin-service"
                    and route.get("route") == "POST /moderation/actions"
                    and route.get("applicability", {}).get("action_category")
                    == "platform_access_ban"
                )
                mutate(platform)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_tenant_moderation_branch_requires_explicit_tenant_id(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        tenant = next(
            route
            for route in baseline["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
            and route.get("applicability", {}).get("action_category")
            == "tenant_restriction"
        )
        self.assertIn("tenant_id", tenant["required_fields"])

        tenant["required_fields"].remove("tenant_id")
        errors = validate_document(self.validator, baseline)

        self.assertTrue(
            any(
                "tenant-restriction branch required_fields must include tenant_id"
                in error
                for error in errors
            ),
            errors,
        )

    def test_malformed_moderation_applicability_fails_closed_without_exception(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        platform = next(
            route
            for route in document["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
            and route.get("applicability", {}).get("action_category")
            == "platform_access_ban"
        )
        platform["applicability"] = []

        errors = validate_document(self.validator, document)

        self.assertTrue(
            any(
                "must select one of the canonical moderation action branches"
                in error
                for error in errors
            ),
            errors,
        )

    def test_malformed_platform_moderation_live_checks_use_canonical_diagnostic(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        platform = next(
            route
            for route in document["routes"]
            if route.get("service") == "logging-admin-service"
            and route.get("route") == "POST /moderation/actions"
            and route.get("applicability", {}).get("action_category")
            == "platform_access_ban"
        )
        platform["required_live_checks"] = None

        errors = validate_document(self.validator, document)

        self.assertTrue(
            any(
                "required_live_checks must be a list of strings" in error
                for error in errors
            ),
            errors,
        )

    def test_owner_route_metadata_is_explicit(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = grouped_routes(document, "game-session-service")
        self.assertTrue(routes["StopSession"])
        for route in routes["StopSession"]:
            self.assertTrue(
                {
                    "current_operator_authorization",
                    "runtime_ownership",
                }.issubset(route["required_live_checks"])
            )
        for route_name in (
            "ToggleFeatureFlag",
            "PauseTicksForScope",
            "ResumeTicksForScope",
            "SetAdmissionPointer",
            "ExecutePreparedVersionCutover",
            "PrepareVersionUpgrade",
        ):
            self.assertTrue(routes[route_name])
            for route in routes[route_name]:
                self.assertEqual("grpc", route["transport"])

    def test_operator_ingress_uses_conditional_membership_generation(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route_names = {
            route
            for service, route in self.validator.OPERATOR_INGRESS_ROUTES
            if service == "logging-admin-service"
        }
        self.assertTrue(route_names)
        routes = grouped_routes(document, "logging-admin-service")
        for route_name in route_names:
            self.assertTrue(routes[route_name])
            variants = routes[route_name]
            if route_name == "POST /moderation/actions":
                variants = [
                    route
                    for route in variants
                    if route["applicability"]["action_category"]
                    == "tenant_restriction"
                ]
                self.assertTrue(
                    variants,
                    f"{route_name} must define a tenant_restriction variant",
                )
            for route in variants:
                self.assertEqual(
                    "conditional_by_operator_role",
                    route["membership_authority_generation_applies"],
                )
                self.assertEqual(
                    {"tenant_role": True, "platformAdmin_global": False},
                    route["membership_authority_generation_condition"],
                )
                self.assertFalse(route["global_platform_admin_membership_required"])
                tenant_branch = next(
                    branch
                    for branch in route["operator_authorization_branches"]
                    if branch["branch"] == "tenant_role"
                )
                self.assertTrue(
                    {
                        "membership_when_tenant_role",
                        "membership_generation",
                        "tenant_generation",
                    }.issubset(tenant_branch["required_live_checks"])
                )
                platform_admin_branch = next(
                    branch
                    for branch in route["operator_authorization_branches"]
                    if branch["branch"] == "platformAdmin_global"
                )
                self.assertIn(
                    "current_operator_roles",
                    platform_admin_branch["required_live_checks"],
                )

    def test_operator_ingress_conditional_shape_is_validated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "logging-admin-service", "POST /feature-flags/toggle"
        )
        route["membership_authority_generation_condition"]["platformAdmin_global"] = (
            True
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "conditional membership generation requires" in error
                for error in errors
            )
        )

    def test_operator_mutation_gate_identities_are_routes_or_explicit_drift(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        errors = []
        self.validator.validate_operator_mutation_support_gate(
            document, document["routes"], errors
        )
        self.assertEqual([], errors)

    def test_operator_mutation_gate_declares_route_status_precedence(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        self.assertEqual(
            ["gate_wins_for_applies_to"],
            baseline["route_status_override_vocabulary"],
        )
        self.assertEqual(
            "gate_wins_for_applies_to",
            baseline["operator_mutation_support_gate"]["route_status_override"],
        )

        mutations = (
            (
                "missing vocabulary",
                lambda document: document.pop("route_status_override_vocabulary"),
                "route_status_override_vocabulary must be a non-empty list of strings",
            ),
            (
                "unknown vocabulary value",
                lambda document: document.__setitem__(
                    "route_status_override_vocabulary", ["route_wins"]
                ),
                (
                    "route_status_override_vocabulary must contain exactly "
                    "['gate_wins_for_applies_to']"
                ),
            ),
            (
                "missing gate override",
                lambda document: document["operator_mutation_support_gate"].pop(
                    "route_status_override"
                ),
                (
                    "operator_mutation_support_gate.route_status_override must be one of "
                    "['gate_wins_for_applies_to']"
                ),
            ),
        )
        for name, mutate, expected_error in mutations:
            with self.subTest(name=name):
                document = copy.deepcopy(baseline)
                mutate(document)
                errors = []
                self.validator.validate_operator_mutation_support_gate(
                    document, document["routes"], errors
                )
                self.assertIn(expected_error, errors)

    def test_operator_mutation_gate_status_precedence_has_positive_and_negative_proof(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        gate = baseline["operator_mutation_support_gate"]
        errors = []
        self.validator.validate_operator_mutation_support_gate(
            baseline, baseline["routes"], errors
        )
        self.assertEqual([], errors)
        self.assertEqual(
            "target_not_currently_routable",
            gate["status"],
        )

        document = copy.deepcopy(baseline)
        document["operator_mutation_support_gate"]["status"] = (
            "current_openapi_operator_surface"
        )
        errors = []
        self.validator.validate_operator_mutation_support_gate(
            document, document["routes"], errors
        )
        self.assertIn(
            "operator_mutation_support_gate.status must be "
            "target_not_currently_routable",
            errors,
        )

        document = copy.deepcopy(baseline)
        route = route_for(
            document, "logging-admin-service", "POST /feature-flags/toggle"
        )
        route["route_status"] = "current_openapi_operator_surface"
        errors = []
        self.validator.validate_operator_mutation_support_gate(
            document, document["routes"], errors
        )
        self.assertIn(
            "operator_mutation_support_gate.applies_to route "
            "logging-admin-service/POST /feature-flags/toggle must declare "
            "route_status target_not_currently_routable when "
            "route_status_override is gate_wins_for_applies_to",
            errors,
        )

    def test_http_operator_session_mutations_are_target_gated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected = set(self.validator.REQUIRED_SESSION_LIFECYCLE_GATE_ROUTES)
        self.assertTrue(
            expected.issubset(
                set(document["operator_mutation_support_gate"]["applies_to"])
            )
        )
        self.assertEqual(
            "target_not_currently_routable",
            document["operator_mutation_support_gate"]["status"],
        )
        for identity in expected:
            service, route_name = identity.split("/", 1)
            route = route_for(document, service, route_name)
            self.assertEqual("target_not_currently_routable", route["route_status"])

        refresh_roles = "game-session-service/POST /sessions/{sessionId}/refresh-roles"
        self.assertNotIn(
            refresh_roles,
            document["operator_mutation_support_gate"]["applies_to"],
        )
        service, route_name = refresh_roles.split("/", 1)
        self.assertEqual(
            "current_openapi_operator_surface",
            route_for(document, service, route_name)["route_status"],
        )

        document["operator_mutation_support_gate"]["applies_to"].remove(
            "game-session-service/POST /sessions"
        )
        errors = []
        self.validator.validate_operator_mutation_support_gate(
            document, document["routes"], errors
        )
        self.assertTrue(
            any(
                "missing required current session lifecycle routes" in error
                for error in errors
            )
        )

    def test_operator_mutation_gate_rejects_unclassified_identity(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["operator_mutation_support_gate"]["coverage_drift"] = [
            entry
            for entry in document["operator_mutation_support_gate"]["coverage_drift"]
            if entry["identity"] != "logging-admin-service/EvaluateModerationPolicy"
        ]
        errors = []
        self.validator.validate_operator_mutation_support_gate(
            document, document["routes"], errors
        )
        self.assertIn(
            "operator_mutation_support_gate identity is neither a route nor explicit "
            "coverage drift: logging-admin-service/EvaluateModerationPolicy",
            errors,
        )

    def test_operator_routes_declare_branch_qualified_live_checks(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected = {
            "tenant_role": {
                "membership_when_tenant_role",
                "membership_generation",
                "tenant_generation",
            },
            "platformAdmin_global": {
                "current_operator_roles",
                "current_global_role",
                "role_appropriate_assurance",
                "target_tenant_generation",
            },
        }
        human_expected = {
            branch: checks
            | {"current_account_generation", "current_token_generation"}
            for branch, checks in expected.items()
        }
        for service, route_name in sorted(self.validator.CONDITIONAL_OPERATOR_ROUTES):
            with self.subTest(service=service, route=route_name):
                document = copy.deepcopy(baseline)
                if (service, route_name) == (
                    "logging-admin-service",
                    "POST /moderation/actions",
                ):
                    route = next(
                        route
                        for route in document["routes"]
                        if route.get("service") == service
                        and route.get("route") == route_name
                        and route.get("applicability", {}).get("action_category")
                        == "tenant_restriction"
                    )
                else:
                    route = route_for(document, service, route_name)
                branches = {
                    branch["branch"]: set(branch["required_live_checks"])
                    for branch in route["operator_authorization_branches"]
                }
                self.assertEqual(expected, branches)

        with self.subTest(route="IssueHumanOperatorAuthorizationReference"):
            document = copy.deepcopy(baseline)
            route = route_for(
                document,
                "account-service",
                "IssueHumanOperatorAuthorizationReference",
            )
            for branch_name in ("non_moderation", "tenant_restriction"):
                with self.subTest(branch=branch_name):
                    tenant_branch = route["conditional_branches"][branch_name]
                    branches = {
                        branch["branch"]: set(branch["required_live_checks"])
                        for branch in tenant_branch["operator_authorization_branches"]
                    }
                    self.assertEqual(human_expected, branches)

            tenant_branch = route["conditional_branches"]["tenant_restriction"]
            platform_admin_branch = next(
                branch
                for branch in tenant_branch["operator_authorization_branches"]
                if branch["branch"] == "platformAdmin_global"
            )
            platform_admin_branch["required_live_checks"].remove(
                "target_tenant_generation"
            )
            errors = []
            self.validator.validate_human_operator_issuance_branches(
                document["routes"],
                errors,
                document=document,
            )
            self.assertTrue(
                any(
                    "IssueHumanOperatorAuthorizationReference"
                    in error
                    and "required_live_checks must equal" in error
                    for error in errors
                )
            )

        for branch_name, missing_check, expected_diagnostic in (
            (
                "tenant_role",
                "tenant_generation",
                "operator route must require tenant_generation",
            ),
            (
                "platformAdmin_global",
                "target_tenant_generation",
                "operator route must require target_tenant_generation",
            ),
        ):
            with self.subTest(branch=branch_name, missing_check=missing_check):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document, "logging-admin-service", "POST /feature-flags/toggle"
                )
                branch = next(
                    branch
                    for branch in route["operator_authorization_branches"]
                    if branch["branch"] == branch_name
                )
                branch["required_live_checks"].remove(missing_check)
                errors = []
                self.validator.validate_generation_applicability(
                    document["routes"], errors
                )
                route_index_value = route_index(document, route)
                self.assertIn(
                    f"routes[{route_index_value}] logging-admin-service "
                    f"POST /feature-flags/toggle {expected_diagnostic}",
                    errors,
                )

    def test_admission_pointer_mutation_requires_expected_version_check(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for route_name in (
            "POST /admission-pointers",
            "POST /admission-pointers/cutover",
        ):
            with self.subTest(route=route_name):
                document = copy.deepcopy(baseline)
                route = route_for(document, "logging-admin-service", route_name)
                self.assertIn("expected_pointer_version", route["required_live_checks"])

                route["required_live_checks"].remove("expected_pointer_version")
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "admission-pointer mutation must require live check "
                        "expected_pointer_version" in error
                        for error in errors
                    )
                )

    def test_game_session_operator_routes_match_ingress_authority_shape(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document = copy.deepcopy(baseline)
        routes = grouped_routes(document, "game-session-service")
        self.assertTrue(self.validator.GAME_SESSION_OPERATOR_ROUTES)
        for route_key in self.validator.GAME_SESSION_OPERATOR_ROUTES:
            service, route_name = route_key
            self.assertEqual("game-session-service", service)
            self.assertTrue(routes[route_name])
            for route in routes[route_name]:
                self.assertEqual(
                    "conditional_by_operator_role",
                    route["membership_authority_generation_applies"],
                )
                self.assertEqual(
                    {"tenant_role": True, "platformAdmin_global": False},
                    route["membership_authority_generation_condition"],
                )
                self.assertTrue(route["tenant_billing_authority_generation_applies"])
                self.assertFalse(route["global_platform_admin_membership_required"])
                self.assertEqual(
                    "target_tenant_generation",
                    route["global_platform_admin_reference_generation_binding"],
                )
                branch_checks = {
                    branch["branch"]: set(branch["required_live_checks"])
                    for branch in route["operator_authorization_branches"]
                }
                self.assertEqual(
                    self.validator.OPERATOR_AUTHORIZATION_BRANCHES,
                    branch_checks,
                )
                self.assertEqual(
                    "logging-admin-service", route["canonical_external_ingress"]
                )
                self.assertEqual(
                    "deny_at_edge_and_migrate_to_logging_admin",
                    route["direct_owner_route_policy"],
                )

        for missing_check in ("tenant_generation", "target_tenant_generation"):
            with self.subTest(missing_check=missing_check):
                document = copy.deepcopy(baseline)
                drifted_route = route_for(
                    document, "game-session-service", "POST /sessions"
                )
                drifted_route_index = route_index(document, drifted_route)
                branch = next(
                    branch
                    for branch in drifted_route["operator_authorization_branches"]
                    if branch["branch"]
                    == (
                        "tenant_role"
                        if missing_check == "tenant_generation"
                        else "platformAdmin_global"
                    )
                )
                checks = branch["required_live_checks"]
                checks.remove(missing_check)
                errors = []
                self.validator.validate_generation_applicability(
                    document["routes"], errors
                )
                self.assertIn(
                    f"routes[{drifted_route_index}] game-session-service POST /sessions "
                    f"operator route must require {missing_check}",
                    errors,
                )

    def test_profile_routes_require_generation_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = grouped_routes(document, "account-service")
        self.assertNotIn("GetProfile", routes)
        self.assertNotIn("UpdateProfile", routes)
        for _, route_name in self.validator.PROFILE_ROUTES:
            self.assertTrue(routes[route_name])
            for route in routes[route_name]:
                self.assertTrue(route["tenant_billing_authority_generation_applies"])
                self.assertTrue(route["membership_authority_generation_applies"])
                self.assertEqual(
                    "control_ui_plus_current_tenant_role", route["auth_path"]
                )
                self.assertEqual("exact_declared_route", route["method_policy"])
                self.assertTrue(
                    {
                        "membership",
                        "membership_generation",
                        "tenant_generation",
                    }.issubset(route["required_live_checks"])
                )

        routes[self.validator.PROFILE_ROUTES[0][1]][0]["required_live_checks"].remove(
            "tenant_generation"
        )
        errors = []
        self.validator.validate_profile_authority_routes(document["routes"], errors)
        self.assertIn(
            "account-service GET /tenants/{tenantId}/profiles/{accountId} must require live check tenant_generation",
            errors,
        )

    def test_profile_route_auth_and_method_policy_are_validated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, *self.validator.PROFILE_ROUTES[0])
        route["auth_path"] = "wrong_auth_path"
        route["method_policy"] = "all_methods"
        errors = []
        self.validator.validate_profile_authority_routes(document["routes"], errors)
        self.assertIn(
            "account-service GET /tenants/{tenantId}/profiles/{accountId} must declare auth_path control_ui_plus_current_tenant_role",
            errors,
        )
        self.assertIn(
            "account-service GET /tenants/{tenantId}/profiles/{accountId} must declare method_policy exact_declared_route",
            errors,
        )

    def test_refresh_roles_uses_owner_authority_and_independent_idempotency(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = grouped_routes(document, "game-session-service")
        grpc = routes["RefreshRoles"][0]
        self.assertEqual("exact_mtls_workload", grpc["auth_path"])
        self.assertNotIn("operator_authorization_reference", grpc)
        self.assertNotIn("delegated_subject", grpc)
        self.assertEqual(
            {"current_session", "current_account_roles"},
            set(grpc["required_live_checks"]),
        )
        self.assertIn("mutation_digest", grpc["required_fields"])
        self.assertIn("IDEMPOTENCY_CONFLICT", grpc["canonical_errors"]["any_of"])
        http = routes["POST /sessions/{sessionId}/refresh-roles"][0]
        self.assertEqual("exact_mtls_workload", http["auth_path"])
        self.assertNotIn("operator_authorization_reference", http)
        self.assertNotIn("delegated_subject", http)
        self.assertEqual(
            {"current_session", "current_account_roles"},
            set(http["required_live_checks"]),
        )
        self.assertEqual(
            "owner_atomic_idempotent_role_refresh_with_durable_result",
            http["mutation_contract"],
        )
        self.assertIn("mutation_digest", http["required_fields"])
        self.assertIn("IDEMPOTENCY_CONFLICT", http["canonical_errors"]["any_of"])

        grpc["auth_path"] = (
            "exact_mtls_workload_plus_account_operator_authorization_reference"
        )
        grpc["operator_authorization_reference"] = "required_and_redeemed_with_account"
        grpc["delegated_subject"] = "operator_authorization_reference"
        grpc["required_live_checks"].append("current_operator_authorization")
        grpc["required_live_checks"].remove("current_account_roles")
        errors = []
        self.validator.validate_refresh_roles_routes(document["routes"], errors)
        self.assertIn(
            "game-session-service RefreshRoles must use exact_mtls_workload auth_path",
            errors,
        )
        self.assertIn(
            "game-session-service RefreshRoles must not receive an operator "
            "authorization reference",
            errors,
        )
        self.assertIn(
            "game-session-service RefreshRoles must not declare a delegated subject",
            errors,
        )

        http["auth_path"] = (
            "control_ui_plus_current_role_and_role_appropriate_assurance"
        )
        http["operator_authorization_reference"] = "account_issued_bounded_reference"
        http["delegated_subject"] = "authenticated_operator"
        http["required_live_checks"].append("current_operator_authorization")
        http["required_live_checks"].remove("current_account_roles")
        http["mutation_contract"] = (
            "durable_intent_then_account_redeemed_owner_idempotent_mutation"
        )
        errors = []
        self.validator.validate_refresh_roles_routes(document["routes"], errors)
        self.assertIn(
            "game-session-service POST /sessions/{sessionId}/refresh-roles must use "
            "exact_mtls_workload auth_path",
            errors,
        )
        self.assertIn(
            "game-session-service POST /sessions/{sessionId}/refresh-roles must not "
            "receive an operator authorization reference",
            errors,
        )
        self.assertIn(
            "game-session-service POST /sessions/{sessionId}/refresh-roles must not "
            "declare a delegated subject",
            errors,
        )
        self.assertIn(
            "game-session-service POST /sessions/{sessionId}/refresh-roles must "
            "require live check current_account_roles",
            errors,
        )
        self.assertIn(
            "game-session-service POST /sessions/{sessionId}/refresh-roles must not "
            "depend on current operator authorization",
            errors,
        )
        self.assertIn(
            "game-session-service POST /sessions/{sessionId}/refresh-roles must use "
            "the owner role-refresh mutation contract",
            errors,
        )
        self.assertIn(
            "game-session-service RefreshRoles must require live check "
            "current_account_roles",
            errors,
        )
        self.assertIn(
            "game-session-service RefreshRoles must not depend on current operator "
            "authorization",
            errors,
        )

    def test_refresh_roles_rejects_malformed_required_fields(self):
        for route_name in (
            "RefreshRoles",
            "POST /sessions/{sessionId}/refresh-roles",
        ):
            with self.subTest(route_name=route_name):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "game-session-service", route_name)
                route_position = route_index(document, route)
                route["required_fields"] = [{"invalid": "field"}]
                errors = validate_document(self.validator, document)
                self.assertEqual(
                    1,
                    errors.count(
                        f"routes[{route_position}] required_fields must be a list of strings"
                    ),
                )
                self.assertTrue(
                    any("must require mutation_digest" in error for error in errors)
                )

    def test_refresh_roles_missing_required_fields_has_one_canonical_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "RefreshRoles")
        route.pop("required_fields")

        errors = validate_document(self.validator, document)

        self.assertFalse(
            any("required_fields must be a list of strings" in error for error in errors)
        )
        self.assertEqual(
            1,
            sum("must require mutation_digest" in error for error in errors),
        )

    def test_refresh_roles_rejects_malformed_canonical_error_any_of(self):
        for route_name in ("RefreshRoles", "POST /sessions/{sessionId}/refresh-roles"):
            for malformed in ("not-a-list", ["IDEMPOTENCY_CONFLICT", 7]):
                with self.subTest(route_name=route_name, malformed=malformed):
                    document = self.validator.yaml.safe_load(
                        MATRIX.read_text(encoding="utf-8")
                    )
                    route = route_for(document, "game-session-service", route_name)
                    route["canonical_errors"]["any_of"] = malformed
                    errors = []
                    self.validator.validate_refresh_roles_routes(
                        document["routes"], errors
                    )
                    label = f"game-session-service {route_name}"
                    self.assertIn(
                        f"{label} canonical_errors.any_of must be a list of strings",
                        errors,
                    )
                    self.assertIn(
                        f"{label} must declare IDEMPOTENCY_CONFLICT",
                        errors,
                    )

    def test_logging_admin_operator_mutations_require_idempotency_conflict(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for service, route_name in sorted(
            self.validator.LOGGING_ADMIN_IDEMPOTENT_OPERATOR_ROUTES
        ):
            if (service, route_name) == (
                "logging-admin-service",
                "POST /moderation/actions",
            ):
                variants = [
                    route
                    for route in document["routes"]
                    if route.get("service") == service
                    and route.get("route") == route_name
                ]
                self.assertEqual(
                    2,
                    len(variants),
                    f"{service} {route_name} must define both moderation-action variants",
                )
            else:
                variants = [route_for(document, service, route_name)]
            for route in variants:
                self.assertIn("mutation_digest", route["required_fields"])
                self.assertIn(
                    "IDEMPOTENCY_CONFLICT",
                    route["canonical_errors"]["any_of"],
                )

        route = route_for(
            document,
            "logging-admin-service",
            "POST /feature-flags/toggle",
        )
        route["canonical_errors"]["any_of"] = []
        errors = []
        self.validator.validate_logging_admin_idempotency(
            document["routes"],
            errors,
        )
        self.assertIn(
            "logging-admin-service POST /feature-flags/toggle must declare "
            "IDEMPOTENCY_CONFLICT",
            errors,
        )

    def test_moderation_idempotency_diagnostics_include_applicability_variant(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for action_category in ("tenant_restriction", "platform_access_ban"):
            with self.subTest(action_category=action_category):
                document = copy.deepcopy(baseline)
                route = next(
                    route
                    for route in document["routes"]
                    if route.get("service") == "logging-admin-service"
                    and route.get("route") == "POST /moderation/actions"
                    and route.get("applicability", {}).get("action_category")
                    == action_category
                )
                route["required_fields"].remove("mutation_digest")
                errors = []
                self.validator.validate_logging_admin_idempotency(
                    document["routes"], errors
                )
                label = self.validator.route_label(route)
                self.assertIn(
                    f"{label} must require mutation_digest for idempotency",
                    errors,
                )
                self.assertNotIn(
                    "logging-admin-service POST /moderation/actions must require "
                    "mutation_digest for idempotency",
                    errors,
                )

    def test_non_moderation_idempotency_diagnostics_ignore_applicability_variant(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document,
            "logging-admin-service",
            "POST /feature-flags/toggle",
        )
        route["applicability"] = {"future": "metadata"}
        route["required_fields"].remove("mutation_digest")
        errors = []
        self.validator.validate_logging_admin_idempotency(
            document["routes"], errors
        )
        self.assertIn(
            "logging-admin-service POST /feature-flags/toggle must require "
            "mutation_digest for idempotency",
            errors,
        )
        self.assertNotIn(
            "logging-admin-service POST /feature-flags/toggle "
            '[variant={"future":"metadata"}] must require mutation_digest '
            "for idempotency",
            errors,
        )

    def test_privileged_operator_routes_require_live_global_role_and_assurance(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document = copy.deepcopy(baseline)
        route = route_for(
            document, "logging-admin-service", "POST /feature-flags/toggle"
        )
        route_position = route_index(document, route)
        platform_branch = next(
            branch
            for branch in route["operator_authorization_branches"]
            if branch["branch"] == "platformAdmin_global"
        )
        platform_branch["required_live_checks"].remove("current_global_role")
        errors = []
        self.validator.validate_generation_applicability(document["routes"], errors)
        self.assertIn(
            f"routes[{route_position}] logging-admin-service POST /feature-flags/toggle "
            "privileged operator route must require live check current_global_role",
            errors,
        )

        document = copy.deepcopy(baseline)
        route = route_for(
            document, "logging-admin-service", "POST /feature-flags/toggle"
        )
        route.pop("role_assurance")
        errors = []
        self.validator.validate_generation_applicability(document["routes"], errors)
        self.assertIn(
            f"routes[{route_position}] logging-admin-service POST /feature-flags/toggle "
            "operator route must declare role_assurance privileged_control_when_global_role",
            errors,
        )

        document = copy.deepcopy(baseline)
        owner_route = route_for(document, "game-session-service", "POST /sessions")
        owner_route_index = route_index(document, owner_route)
        owner_route.pop("canonical_external_ingress")
        errors = []
        self.validator.validate_generation_applicability(document["routes"], errors)
        self.assertIn(
            f"routes[{owner_route_index}] game-session-service POST /sessions "
            "must declare canonical_external_ingress logging-admin-service",
            errors,
        )

    def test_route_live_checks_cache_rejects_stale_identity_entries(self):
        route = {"required_live_checks": ["first_check"]}
        cache = {}
        errors = []

        cache[(id(route), "required_live_checks")] = (
            object(),
            {"stale_check"},
        )
        checks = self.validator.route_live_checks(route, "route", errors, cache)
        self.assertEqual({"first_check"}, checks)
        self.assertIs(cache[(id(route), "required_live_checks")][0], route)
        self.assertEqual([], errors)

    def test_live_checks_cache_is_scoped_to_source_identity_and_field_name(self):
        source = {}
        cache = {}
        errors = []

        first = self.validator.cached_live_checks(
            source,
            ["first_check"],
            "first field",
            errors,
            cache,
        )
        second = self.validator.cached_live_checks(
            source,
            ["second_check"],
            "second field",
            errors,
            cache,
        )

        self.assertEqual({"first_check"}, first)
        self.assertEqual({"second_check"}, second)
        self.assertEqual([], errors)

    def test_required_fields_cache_rejects_stale_identity_and_scopes_field_name(self):
        source = {}
        cache = {}
        errors = []

        cache[(id(source), "stale field")] = (object(), ["stale_field"])
        fields = self.validator.cached_required_fields(
            source,
            ["first_field"],
            "stale field",
            errors,
            cache,
        )
        other_fields = self.validator.cached_required_fields(
            source,
            ["second_field"],
            "other field",
            errors,
            cache,
        )

        self.assertEqual(["first_field"], fields)
        self.assertEqual(["second_field"], other_fields)
        self.assertIs(cache[(id(source), "stale field")][0], source)
        self.assertEqual([], errors)

    def test_multi_profile_unknown_name_is_not_resolved(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "ToggleFeatureFlag")
        route["accepted_token_profiles"] = ["control-ui", "unknown-profile"]
        route["accepted_token_profile_audiences"] = {
            "control-ui": "control-ui",
            "unknown-profile": "unknown",
        }
        route["token_type"] = "control_plane_user"
        route["token_issuer"] = "firemud-account-service"
        errors = validate_document(self.validator, document)
        self.assertTrue(any("uses unknown token profiles" in error for error in errors))
        self.assertFalse(
            any(
                "exactly one token profile per receiver policy" in error
                for error in errors
            )
        )

    def test_non_internal_single_profile_predicates_are_validated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "logging-admin-service", "POST /feature-flags/toggle"
        )
        route["token_type"] = "wrong_token_type"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "token predicates must exactly match profile 'control-ui'" in error
                for error in errors
            )
        )

    def test_non_internal_single_profile_predicates_cannot_be_implicit(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "logging-admin-service", "POST /feature-flags/toggle"
        )
        for field in ("token_type", "token_issuer", "token_audience"):
            route.pop(field)
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "token predicates must exactly match profile 'control-ui'" in error
                for error in errors
            )
        )

    def test_non_internal_omitted_profiles_use_no_profile_predicates(self):
        for field in ("token_type", "token_issuer", "token_audience"):
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "game-session-service", "PLAY")
                route.pop("accepted_token_profiles")
                route[field] = "unexpected"
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "token_type/token_issuer/token_audience as none" in error
                        for error in errors
                    )
                )

    def test_non_internal_multi_profile_predicates_cannot_be_implicit(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = configure_multi_profile_route(document)
        route.pop("token_type")
        route.pop("token_issuer")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "multi-profile routes must declare token_type/token_issuer" in error
                for error in errors
            )
        )

    def test_malformed_mtls_shape_does_not_emit_duplicate_spiffe_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "StartSession")
        route["mtls_callers"]["any_of"] = "not-a-list"
        errors = validate_document(self.validator, document)
        structural_error = (
            "game-session-service StartSession mtls_callers.any_of "
            "must be a non-empty list of strings"
        )
        concrete_error = (
            "game-session-service StartSession mtls_callers.any_of "
            "must contain concrete spiffe:// identities"
        )
        self.assertEqual(1, errors.count(structural_error))
        self.assertNotIn(concrete_error, errors)

    def test_route_without_caller_policies_reports_method_policy_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "ToggleFeatureFlag")
        route["method_policy"] = "all_methods"
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            errors.count(
                "game-session-service ToggleFeatureFlag must declare method_policy exact_declared_route"
            ),
        )

    def test_profile_routes_bind_every_role_to_the_caller(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for service, route_name in self.validator.PROFILE_ROUTES:
            route = route_for(document, service, route_name)
            self.assertEqual(
                "caller_account_id", route["subject_binding"]
            )
            self.assertNotIn("self_only_roles", route)
            self.assertEqual(
                self.validator.PROFILE_TARGET_SUBJECT_BINDING,
                route["target_subject_binding"],
            )
            self.assertEqual("forbidden", route["platform_admin_override"])

    def test_profile_routes_reject_role_subject_bypasses(self):
        mutations = (
            (
                "self_only_roles",
                lambda route: route.__setitem__("self_only_roles", ["tenantAdmin"]),
                "must not declare self_only_roles",
            ),
            (
                "target_subject_binding",
                lambda route: route.__setitem__(
                    "target_subject_binding", "explicit_target_account_id"
                ),
                (
                    "must declare target_subject_binding "
                    f"{self.validator.PROFILE_TARGET_SUBJECT_BINDING}"
                ),
            ),
            (
                "subject_binding",
                lambda route: route.__setitem__(
                    "subject_binding", "explicit_target_account_id"
                ),
                "must declare subject_binding caller_account_id",
            ),
            (
                "platform_admin_override",
                lambda route: route.__setitem__(
                    "platform_admin_override", "platformAdmin_only"
                ),
                "must declare platform_admin_override forbidden",
            ),
        )
        for service, route_name in self.validator.PROFILE_ROUTES:
            for mutation_name, mutate, expected_error in mutations:
                with self.subTest(route=route_name, mutation=mutation_name):
                    document = self.validator.yaml.safe_load(
                        MATRIX.read_text(encoding="utf-8")
                    )
                    matching = self.validator.matching_routes(
                        document["routes"], service, route_name
                    )
                    self.assertTrue(matching)
                    for matched_route in matching:
                        mutate(matched_route)

                    errors = validate_document(self.validator, document)
                    for matched_route in matching:
                        self.assertIn(
                            f"{self.validator.route_label(matched_route)} "
                            f"{expected_error}",
                            errors,
                        )

    def test_account_subject_routes_use_explicit_self_service_and_override_branches(
        self,
    ):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_branches = {
            "self_service": {
                "target_subject_binding": "exact_caller_account_id",
                "required_live_checks": {"current_account_generation"},
            },
            "platformAdmin_override": {
                "target_subject_binding": "explicit_target_account_id",
                "required_live_checks": {
                    "issuer_generation",
                    "account_generation",
                    "current_global_role",
                    "role_appropriate_assurance",
                },
            },
        }
        for route_name in ("ExportAccount", "DeleteAccount"):
            with self.subTest(route=route_name):
                route = route_for(document, "account-service", route_name)
                self.assertEqual("account_scoped", route["classification"])
                self.assertEqual("caller_account_id", route["subject_binding"])
                self.assertEqual("platformAdmin_only", route["platform_admin_override"])
                branches = {
                    branch["branch"]: {
                        "target_subject_binding": branch["target_subject_binding"],
                        "required_live_checks": set(branch["required_live_checks"]),
                    }
                    for branch in route["account_authorization_branches"]
                }
                self.assertEqual(expected_branches, branches)
                self.assertNotIn("current_global_role", route["required_live_checks"])
                self.assertNotIn(
                    "role_appropriate_assurance", route["required_live_checks"]
                )
                self.assertNotIn(
                    "current_account_generation", route["required_live_checks"]
                )

        export = route_for(document, "account-service", "ExportAccount")
        self.assertEqual(
            "asynchronous_versioned_cross_owner_export_manifest",
            export["response_profile"],
        )
        delete = route_for(document, "account-service", "DeleteAccount")
        self.assertEqual(
            "pending_delete_advances_account_generation_then_runs_retryable_cross_owner_erasure",
            delete["mutation_contract"],
        )
        self.assertEqual("control-ui", export["token_audience"])
        self.assertEqual("firemud-account-service", export["token_issuer"])

    def test_account_subject_global_override_retains_generation_fences(self):
        for route_name in ("ExportAccount", "DeleteAccount"):
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", route_name)
                branch = next(
                    branch
                    for branch in route["account_authorization_branches"]
                    if branch["branch"] == "platformAdmin_override"
                )
                branch["required_live_checks"].remove("issuer_generation")
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "platformAdmin_override" in error
                        and "required_live_checks must equal" in error
                        for error in errors
                    )
                )

    def test_account_subject_routes_reject_missing_or_mixed_branch_checks(self):
        for route_name in ("ExportAccount", "DeleteAccount"):
            with self.subTest(route=route_name):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", route_name)
                route["account_authorization_branches"] = [
                    route["account_authorization_branches"][0]
                ]
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "account_authorization_branches must contain exactly" in error
                        for error in errors
                    )
                )

                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", route_name)
                self_service = next(
                    branch
                    for branch in route["account_authorization_branches"]
                    if branch["branch"] == "self_service"
                )
                self_service["required_live_checks"] = ["current_global_role"]
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "self_service" in error
                        and "required_live_checks must equal" in error
                        for error in errors
                    )
                )

                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", route_name)
                platform_branch = next(
                    branch
                    for branch in route["account_authorization_branches"]
                    if branch["branch"] == "platformAdmin_override"
                )
                platform_branch["required_live_checks"].remove(
                    "role_appropriate_assurance"
                )
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "platformAdmin_override" in error
                        and "required_live_checks must equal" in error
                        for error in errors
                    )
                )

    def test_account_subject_routes_reject_branch_only_checks_in_common_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "ExportAccount")
        route["required_live_checks"].append("role_appropriate_assurance")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "required_live_checks must not duplicate branch-qualified checks"
                in error
                for error in errors
            )
        )

    def test_export_tenant_data_is_billing_safe_and_membership_bound(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "ExportTenantData")
        self.assertEqual("billing_safe_tenant", route["classification"])
        self.assertFalse(route["tenant_billing_authority_generation_applies"])
        self.assertNotIn("tenant_generation", route["required_live_checks"])
        self.assertTrue(route["membership_authority_generation_applies"])
        self.assertIn("membership_generation", route["required_live_checks"])
        self.assertIn("membership", route["required_live_checks"])
        self.assertIn("current_operator_roles", route["required_live_checks"])

    def test_all_billing_safe_tenant_routes_require_route_class_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if route.get("classification") == "billing_safe_tenant"
        ]
        self.assertTrue(routes, "matrix must define billing_safe_tenant routes")
        expected_checks = {
            "issuer_generation",
            "account_generation",
            "current_operator_roles",
            "membership",
            "membership_generation",
            "membership_version",
        }
        for route in routes:
            with self.subTest(route=route["route"]):
                self.assertTrue(
                    expected_checks.issubset(set(route["required_live_checks"]))
                )
                self.assertEqual(["tenantAdmin"], route["roles"]["any_of"])

    def test_billing_safe_tenant_route_role_check_cannot_be_omitted(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = next(
            route
            for route in document["routes"]
            if route.get("classification") == "billing_safe_tenant"
        )
        route["required_live_checks"].remove("current_operator_roles")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "is missing route-class authority checks: ['current_operator_roles']"
                in error
                for error in errors
            )
        )

    def test_billing_safe_tenant_route_role_must_remain_tenant_admin(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = next(
            route
            for route in document["routes"]
            if route.get("classification") == "billing_safe_tenant"
        )
        route["roles"]["any_of"] = ["support"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "billing_safe_tenant roles.any_of must be ['tenantAdmin']" in error
                for error in errors
            )
        )

    def test_play_rechecks_membership_generation(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "PLAY")
        self.assertTrue(route["tenant_authority_generation_applies"])
        self.assertTrue(route["membership_authority_generation_applies"])
        self.assertTrue(route["membership_version_applies"])
        self.assertNotIn("membership_authority_generation_condition", route)
        self.assertTrue(
            self.validator.REQUIRED_PLAY_GENERATION_CHECKS.issubset(
                set(route["required_live_checks"])
            )
        )
        route["required_live_checks"].remove("tenant_authority_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "game-session-service PLAY is missing exact selected-tenant generation checks"
                in error
                for error in errors
            )
        )

        route["required_live_checks"].append("target_tenant_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "game-session-service PLAY must use tenant_authority_generation "
                "rather than target_tenant_generation" in error
                for error in errors
            )
        )

        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "PLAY")
        route["required_live_checks"].append("tenant_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "game-session-service PLAY must use tenant_authority_generation "
                "rather than tenant_generation" in error
                for error in errors
            )
        )

        route["classification"] = "player_bootstrap_tenant"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "game-session-service PLAY must use classification gameplay_admission"
                in error
                for error in errors
            )
        )

    def test_play_admission_composes_common_checks_with_selected_branch_metadata(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "PLAY")
        self.assertIn("TENANT_BILLING_BLOCKED", route["canonical_errors"]["any_of"])
        selection = route["admission_mode_selection"]
        common = set(selection["required_live_checks"])
        self.assertEqual(
            common,
            self.validator.REQUIRED_GAMEPLAY_ADMISSION_COMMON_CHECKS,
        )
        self.assertEqual(
            common
            | set(selection["branches"]["returning_membership"]["required_live_checks"]),
            {
                "runtime_entitlements",
                "admission_pointer",
                "membership",
                "membership_generation",
                "realm_visibility",
            },
        )
        self.assertNotIn(
            "public_production_admission",
            selection["branches"]["returning_membership"]["required_live_checks"],
        )
        self.assertEqual(
            common
            | set(
                selection["branches"]["grant_backed_private_or_playtest"][
                    "required_live_checks"
                ]
            ),
            {
                "runtime_entitlements",
                "admission_pointer",
                "membership",
                "membership_generation",
                "conditional_realm_access_grant",
            },
        )
        self.assertTrue(common.issubset(set(route["required_live_checks"])))
        self.assertIn("tenant_authority_generation", route["required_live_checks"])

    def test_play_rejects_legacy_conditional_membership_generation(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "PLAY")
        route["membership_authority_generation_applies"] = (
            "conditional_by_admission_mode"
        )
        errors = []
        self.validator.validate_generation_applicability(document["routes"], errors)
        self.assertTrue(
            any(
                "membership_authority_generation_applies must be one of" in error
                for error in errors
            )
        )

    def test_true_membership_generation_requires_live_check(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, *self.validator.PROFILE_ROUTES[0])
        route["required_live_checks"].remove("membership_generation")
        errors = []
        self.validator.validate_generation_applicability(document["routes"], errors)
        self.assertTrue(
            any(
                "account-service GET /tenants/{tenantId}/profiles/{accountId} membership_authority_generation_applies=true "
                "requires live check membership_generation" in error
                for error in errors
            )
        )

    def test_resume_ingress_and_owner_require_recovery_gate(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for service, route_name in (
            ("logging-admin-service", "POST /tick-remediation/resume"),
            ("game-session-service", "ResumeTicksForScope"),
        ):
            with self.subTest(service=service, route=route_name):
                route = route_for(document, service, route_name)
                self.assertIn("recovery_resume_gate", route["required_live_checks"])

    def test_route_class_branch_table_matches_canonical_branches(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        branches = {
            (entry["classification"], entry["branch"]): entry
            for entry in document["route_class_branch_table"]
        }
        self.assertEqual(
            set(self.validator.EXPECTED_ROUTE_CLASS_BRANCHES), set(branches)
        )
        self.assertEqual(
            "omitted",
            branches[("billing_safe_tenant", "tenantAdmin")]["generations"]["tenant"],
        )
        self.assertEqual(
            "not_required",
            branches[("cross_tenant_support_safe", "support_global")][
                "privileged_control"
            ],
        )
        self.assertEqual(
            "required",
            branches[("cross_tenant_support_safe", "platformAdmin_global")][
                "privileged_control"
            ],
        )

    def test_route_class_branch_table_rejects_intentional_omission_drift(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        entry = next(
            entry
            for entry in document["route_class_branch_table"]
            if entry["classification"] == "billing_safe_tenant"
        )
        entry["generations"]["membership"] = "omitted"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "billing_safe_tenant tenantAdmin.generations.membership must be 'required'"
                in error
                for error in errors
            )
        )

    def test_route_class_branch_table_reports_non_string_keys_without_raising(self):
        for field, value in (
            ("classification", ["tenant_regular"]),
            ("branch", {"name": "tenant_role"}),
        ):
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                entry = document["route_class_branch_table"][0]
                entry[field] = value
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"route_class_branch_table[0].{field} must be a string",
                    errors,
                )
                self.assertTrue(
                    any(
                        "must contain exactly the canonical route-class branches"
                        in error
                        for error in errors
                    )
                )

    def test_route_class_branch_table_duplicate_key_keeps_first_entry(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        duplicate = copy.deepcopy(document["route_class_branch_table"][0])
        duplicate["privileged_control"] = "unsupported"
        duplicate_index = len(document["route_class_branch_table"])
        document["route_class_branch_table"].append(duplicate)
        errors = validate_document(self.validator, document)
        self.assertIn(
            f"route_class_branch_table[{duplicate_index}] duplicates route-class branch "
            "('account_scoped', 'platformAdmin_global')",
            errors,
        )
        self.assertFalse(
            any(
                "account_scoped platformAdmin_global must declare privileged_control="
                in error
                for error in errors
            )
        )

    def test_route_class_branch_table_reports_invalid_privileged_control_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        entry = document["route_class_branch_table"][0]
        entry["privileged_control"] = "unsupported"
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            errors.count(
                "route_class_branch_table account_scoped "
                "platformAdmin_global.privileged_control must be one of "
                "['establishes_window', 'not_required', 'required']"
            ),
        )
        self.assertFalse(
            any(
                "account_scoped platformAdmin_global must declare privileged_control="
                in error
                for error in errors
            )
        )

    def test_join_pre_membership_contract_is_explicit(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected = {
            "public_production_visibility",
            "public_production_admission",
            "runtime_entitlements",
            "admission_pointer",
            "idempotency",
        }
        exception = document["tenant_membership_policy"][
            "public_production_join_exception"
        ]
        self.assertEqual(expected, set(exception["required_pre_membership_checks"]))
        for service, route_name in self.validator.JOIN_ROUTES_REQUIRING_POINTER_ERROR:
            route = route_for(document, service, route_name)
            self.assertTrue(expected.issubset(set(route["required_live_checks"])))
            self.assertEqual(
                "caller_bound_after_validation", route["membership_creation"]
            )

    def test_account_join_routes_declare_invalid_scope_denial(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for route_name in (
            "POST /auth/bootstrap/join",
            "JoinPublicProductionMembership",
        ):
            with self.subTest(route_name=route_name):
                route = route_for(document, "account-service", route_name)
                self.assertIn("CONNECT_SCOPE_INVALID", route["canonical_errors"]["any_of"])

    def test_membership_writer_requires_current_account_state_and_pending_deletion_gate(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        self.assertNotIn(
            "EnsurePublicProductionPlayerMembership",
            {route["route"] for route in baseline["routes"]},
        )
        route = route_for(
            baseline, *self.validator.MEMBERSHIP_WRITER_ROUTE
        )
        self.assertTrue(
            self.validator.REQUIRED_MEMBERSHIP_WRITER_CHECKS.issubset(
                set(route["required_live_checks"])
            )
        )
        for missing_check in self.validator.REQUIRED_MEMBERSHIP_WRITER_CHECKS:
            with self.subTest(missing_check=missing_check):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    *self.validator.MEMBERSHIP_WRITER_ROUTE,
                )
                route["required_live_checks"].remove(missing_check)
                errors = []
                self.validator.validate_membership_writer_route(
                    document["routes"], errors
                )
                self.assertTrue(
                    any("missing membership-writer checks" in error for error in errors)
                )

    def test_join_pre_membership_checks_are_validated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "JOIN")
        route["required_live_checks"].remove("idempotency")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "game-session-service JOIN is missing pre-membership checks" in error
                for error in errors
            )
        )

    def test_join_exception_routes_reject_unhashable_and_non_string_entries(self):
        for malformed_entry in (
            ["game-session-service", {"route": "JOIN"}],
            ["game-session-service", ["JOIN"]],
            ["game-session-service", 7],
        ):
            with self.subTest(malformed_entry=malformed_entry):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                exception = document["tenant_membership_policy"][
                    "public_production_join_exception"
                ]
                exception["routes"][0] = malformed_entry
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "tenant_membership_policy.public_production_join_exception."
                    "routes[0] must be a two-item list of strings",
                    errors,
                )

    def test_join_exception_routes_keep_exact_valid_route_set_comparison(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        exception = document["tenant_membership_policy"][
            "public_production_join_exception"
        ]
        exception["routes"].append(["account-service", "UnexpectedRoute"])
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "public-production exception must enumerate exactly" in error
                for error in errors
            )
        )

    def test_fresh_authority_evidence_excludes_bound_ordinary_gameplay_rereads(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        fresh = document["authority_evidence_policy"]["fail_closed_fresh_evidence"]
        self.assertEqual(
            {
                "admission",
                "play",
                "renewal",
                "reconnect",
                "resume",
                "protected_control_plane_mutation",
            },
            set(fresh["applies_to"]),
        )
        self.assertEqual("AUTH_UNAVAILABLE", fresh["unreachable_or_timeout"])
        self.assertEqual(
            "AUTH_SESSION_REVOKED",
            fresh["reachable_invalid_or_ambiguous"],
        )
        self.assertTrue(fresh["route_specific_canonical_errors_precedence"])
        bound = document["authority_evidence_policy"]["bound_ordinary_gameplay"]
        self.assertFalse(bound["pointer_authority_reread"])
        self.assertEqual(
            {"bound_game_instance", "runtime_fence"}, set(bound["required_fences"])
        )

    def test_fresh_authority_evidence_requires_distinct_failure_outcomes(self):
        cases = (
            (
                "unreachable_or_timeout",
                "AUTH_SESSION_REVOKED",
                "must fail closed with AUTH_UNAVAILABLE",
            ),
            (
                "reachable_invalid_or_ambiguous",
                "AUTH_UNAVAILABLE",
                "must fail closed with AUTH_SESSION_REVOKED",
            ),
            (
                "route_specific_canonical_errors_precedence",
                False,
                "must give route-specific canonical_errors precedence",
            ),
        )
        for field, invalid_value, expected_error in cases:
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                document["authority_evidence_policy"]["fail_closed_fresh_evidence"][
                    field
                ] = invalid_value
                errors = []
                self.validator.validate_authority_evidence_policy(document, errors)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    errors,
                )

    def test_authority_evidence_vocabularies_reject_malformed_values(self):
        cases = (
            (
                "fail_closed_fresh_evidence",
                "applies_to",
                "authority_evidence_policy.fail_closed_fresh_evidence.applies_to",
            ),
            (
                "bound_ordinary_gameplay",
                "required_fences",
                "authority_evidence_policy.bound_ordinary_gameplay.required_fences",
            ),
        )
        for section, field, error_field in cases:
            for malformed in (None, 7, {"value": "invalid"}, ["valid", 7]):
                with self.subTest(section=section, field=field, malformed=malformed):
                    document = self.validator.yaml.safe_load(
                        MATRIX.read_text(encoding="utf-8")
                    )
                    document["authority_evidence_policy"][section][field] = malformed
                    errors = []
                    self.validator.validate_authority_evidence_policy(document, errors)
                    self.assertIn(f"{error_field} must be a list of strings", errors)

    def test_ws_game_defers_membership_to_downstream_admission(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if route.get("service") == "spring-cloud-gateway"
            and route.get("route") == "/ws/game/**"
        ]
        self.assertEqual(2, len(routes))
        for route in routes:
            self.assertFalse(route["tenant_billing_authority_generation_applies"])
            self.assertFalse(route["membership_authority_generation_applies"])
            downstream = route["downstream_admission_contract"]
            self.assertFalse(downstream["tenant_billing_authority_generation_applies"])
            self.assertEqual(
                "required_fail_closed", downstream["admission_mode_selection"]
            )
            self.assertEqual(
                {
                    "public_production_onboarding",
                    "returning_membership",
                    "grant_backed_private_or_playtest",
                },
                set(downstream["required_mode_branches"]),
            )

    def test_ws_game_downstream_membership_contract_is_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = next(
            route
            for route in document["routes"]
            if route.get("service") == "spring-cloud-gateway"
            and route.get("route") == "/ws/game/**"
            and {"connection_mode": "trusted_tcp_proxy"}
            in route.get("applicability", {}).get("all_of", [])
        )
        route["downstream_admission_contract"]["admission_mode_selection"] = (
            "public_production_onboarding"
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "/ws/game/** trusted_tcp_proxy downstream_admission_contract must require fail-closed admission mode selection"
                in error
                for error in errors
            )
        )

    def test_cross_tenant_safe_routes_do_not_require_target_membership(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        matched_routes = [
            route
            for route in document["routes"]
            if route.get("classification")
            in {"cross_tenant_support_safe", "cross_tenant_billing_safe"}
        ]
        self.assertTrue(matched_routes)
        for route in matched_routes:
            self.assertFalse(route["tenant_billing_authority_generation_applies"])
            self.assertFalse(route["membership_authority_generation_applies"])
            self.assertNotIn("membership", route["required_live_checks"])
            self.assertNotIn("membership_generation", route["required_live_checks"])

    def test_unknown_live_check_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "WORLDS_PUBLIC")
        route["required_live_checks"] = ["unknown_check"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any("outside the closed vocabulary" in error for error in errors)
        )

    def test_unknown_auth_path_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "Authenticate")
        route["auth_path"] = "mtls_workload"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "auth_path contains values outside the closed vocabulary" in error
                for error in errors
            )
        )

    def test_nested_unknown_auth_path_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetTenantEntitlementsForRuntime"
        )
        route["caller_policies"][0]["auth_path"] = (
            "mtls_workload_plus_current_token_generation"
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "auth_path contains values outside the closed vocabulary" in error
                for error in errors
            )
        )

    def test_caller_policy_unknown_token_profile_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetTenantEntitlementsForRuntime"
        )
        policy = next(
            policy
            for policy in route["caller_policies"]
            if policy.get("caller") == "game-session-service"
        )
        policy["accepted_token_profiles"] = ["unknown-profile"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "uses unknown token profiles" in error and "unknown-profile" in error
                for error in errors
            )
        )

    def test_outer_route_unknown_token_profile_is_reported_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document,
            "account-service",
            "IssueHumanOperatorAuthorizationReference",
        )
        route["accepted_token_profiles"] = ["unknown-profile"]
        errors = []
        token_profiles = self.validator.validate_token_profiles(document, errors)
        self.validator.validate_receiver_predicates([route], token_profiles, errors)
        self.assertEqual(
            ["matrix.routes[0] uses unknown token profiles: ['unknown-profile']"],
            errors,
        )

    def test_malformed_route_profiles_are_reported_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "ToggleFeatureFlag")
        route_position = route_index(document, route)
        route["accepted_token_profiles"] = "control-ui"
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            errors.count(
                f"matrix.routes[{route_position}] accepted_token_profiles must be a list of strings"
            ),
        )

    def test_empty_token_profiles_require_none_predicates(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "PLAY")
        errors = validate_document(self.validator, document)
        self.assertEqual([], errors)

        route["issued_token_state"] = "none"
        errors = validate_document(self.validator, document)
        self.assertEqual([], errors)

        route["issued_token_state"] = None
        route_position = route_index(document, route)
        errors = validate_document(self.validator, document)
        self.assertEqual(
            [
                (
                    f"matrix.routes[{route_position}] issued_token_state must be omitted or "
                    "'none' when accepted token profiles are empty"
                )
            ],
            errors,
        )

        route["issued_token_state"] = "current_exact_active_registry_record"
        errors = validate_document(self.validator, document)
        self.assertIn(
            f"matrix.routes[{route_position}] issued_token_state must be omitted or "
            "'none' when accepted token profiles are empty",
            errors,
        )

        route["token_audience"] = "gameplay"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                error.startswith("matrix.routes[")
                and "token_type/token_issuer/token_audience as none" in error
                for error in errors
            )
        )

    def test_named_no_jwt_routes_use_explicit_none_metadata(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for service, route_name in self.validator.EXPLICIT_NO_JWT_ROUTES:
            route = route_for(document, service, route_name)
            with self.subTest(service=service, route=route_name):
                self.assertEqual([], route["accepted_token_profiles"])
                self.assertEqual("none", route["token_type"])
                self.assertEqual("none", route["token_issuer"])
                self.assertEqual("none", route["token_audience"])

    def test_named_no_jwt_routes_reject_omitted_metadata(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "LOGIN")
        route["service"] = " game-session-service "
        route["route"] = " LOGIN "
        route.pop("accepted_token_profiles")
        route.pop("token_type")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "must explicitly declare accepted_token_profiles=[]" in error
                for error in errors
            )
        )

    def test_route_set_key_trims_components_for_policy_lookups(self):
        for route_set in (
            self.validator.CONDITIONAL_OPERATOR_ROUTES,
            self.validator.ADMISSION_POINTER_MUTATION_ROUTES,
            self.validator.GAME_SESSION_OPERATOR_ROUTES,
            self.validator.ACCOUNT_SUBJECT_BOUND_ROUTES,
        ):
            service, route_name = next(iter(route_set))
            with self.subTest(service=service, route=route_name):
                self.assertIn(
                    self.validator.route_set_key(
                        {"service": f" {service} ", "route": f" {route_name} "}
                    ),
                    route_set,
                )

    def test_route_resolution_trims_padded_route_metadata(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "LOGIN")
        route["service"] = " game-session-service "
        route["route"] = " LOGIN "

        errors = []
        self.assertEqual(
            [route],
            self.validator.matching_routes(
                document["routes"], "game-session-service", "LOGIN"
            ),
        )
        self.assertIs(
            route,
            self.validator.resolve_unique_route(
                document["routes"],
                "game-session-service",
                "LOGIN",
                errors,
            ),
        )
        self.assertEqual([], errors)

    def test_malformed_token_profiles_skip_predicate_validation_after_shape_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "PLAY")
        route["accepted_token_profiles"] = ["gameplay-connect", 7]
        route["token_type"] = "unexpected"
        route["token_issuer"] = "unexpected"
        route["token_audience"] = "unexpected"
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            sum(
                error.endswith("accepted_token_profiles must be a list of strings")
                for error in errors
            ),
        )
        self.assertFalse(
            any(
                error.startswith("matrix.routes[")
                and "token_type/token_issuer/token_audience as none" in error
                for error in errors
            )
        )

    def test_malformed_route_identities_do_not_report_equality_after_shape_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirement = document["role_assurance"][
            "privileged_control_when_global_role"
        ]["requirements"]["platformAdmin"]
        requirement["applies_to"]["route_identities"] = [7]
        errors = []
        self.validator.validate_role_assurance(document, errors)
        self.assertEqual(
            [
                (
                    "role_assurance.privileged_control_when_global_role.requirements."
                    "platformAdmin.applies_to.route_identities must be a list of strings"
                )
            ],
            errors,
        )

    def test_multi_profile_route_without_issued_token_state_mapping_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        configure_multi_profile_route(document)
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "have no explicit issued_token_state mapping" in error
                for error in errors
            )
        )

    def test_multi_profile_route_reports_audience_map_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = configure_multi_profile_route(document)
        route["accepted_token_profile_audiences"] = {"control-ui": "control-ui"}
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "accepted token audience keys must equal accepted profiles" in error
                for error in errors
            )
        )
        self.assertFalse(
            any(
                "exactly one token profile per receiver policy" in error
                for error in errors
            )
        )

    def test_duplicate_profile_preserves_first_definition(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["token_profiles"].append(
            {
                "profile": "control-ui",
                "type": "different_type",
                "issuer": "firemud-account-service",
                "audience": "different-audience",
            }
        )
        errors = []
        profiles = self.validator.validate_token_profiles(document, errors)
        self.assertTrue(
            any("duplicate profile 'control-ui'" in error for error in errors)
        )
        self.assertEqual("control-ui", profiles["control-ui"]["audience"])

    def test_route_status_vocabulary_is_declared_and_closed(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        errors = []
        statuses = self.validator.validate_route_status_vocabulary(document, errors)
        self.assertEqual(
            {"current_openapi_operator_surface", "target_not_currently_routable"},
            statuses,
        )
        self.assertEqual([], errors)

        document["route_status_vocabulary"].append("current_openapi_operator_surface")
        errors = []
        self.validator.validate_route_status_vocabulary(document, errors)
        self.assertEqual(
            ["route_status_vocabulary must not contain duplicates"], errors
        )

    def test_route_status_uses_declared_vocabulary(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = next(
            route
            for route in document["routes"]
            if route.get("route_status") == "target_not_currently_routable"
        )
        route["route_status"] = "declared_but_not_current"
        document["route_status_vocabulary"].append("declared_but_not_current")
        errors = []
        statuses = self.validator.validate_route_status_vocabulary(document, errors)
        self.validator.validate_route_statuses(document["routes"], statuses, errors)
        self.assertTrue(
            any(
                "route_status_vocabulary must contain exactly" in error
                for error in errors
            )
        )

        document["route_status_vocabulary"].remove("declared_but_not_current")
        errors = []
        statuses = self.validator.validate_route_status_vocabulary(document, errors)
        self.validator.validate_route_statuses(document["routes"], statuses, errors)
        self.assertTrue(any("route_status must be one of" in error for error in errors))

    def test_route_status_may_be_omitted_without_implying_routability(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "POST /sessions")
        route.pop("route_status")
        errors = []
        statuses = self.validator.validate_route_status_vocabulary(document, errors)
        self.validator.validate_route_statuses(document["routes"], statuses, errors)
        self.assertEqual([], errors)

    def test_account_audit_readback_is_routable_but_ingress_stays_gated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        create = route_for(document, "logging-admin-service", "CreateLogEvent")
        readback = route_for(document, "logging-admin-service", "ReadLogEventReceipt")

        self.assertEqual("target_not_currently_routable", create["route_status"])
        self.assertEqual("current_openapi_operator_surface", readback["route_status"])
        auth_fields = (
            "classification",
            "auth_path",
            "issued_token_state",
            "accepted_token_profiles",
            "token_type",
            "token_issuer",
            "token_audience",
            "method_policy",
            "allowed_callers",
            "mtls_callers",
            "end_user_token_required",
        )
        create_auth = {field: create[field] for field in auth_fields}
        readback_auth = {field: readback[field] for field in auth_fields}
        self.assertEqual(create_auth, readback_auth)


    def test_first_walk_browser_sign_in_is_exact_gateway_workload(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "AccountBrowserSignInService/IssuePlayerBootstrap"
        )
        expected = {
            "transport": "grpc",
            "scope": "account",
            "classification": "internal_workload",
            "auth_path": "exact_mtls_workload",
            "method_policy": "exact_declared_route",
            "route_status": "target_not_currently_routable",
            "allowed_callers": {"any_of": ["spring-cloud-gateway"]},
            "mtls_callers": {
                "any_of": ["spiffe://firemud/ns/playable-dev/sa/spring-cloud-gateway"]
            },
            "end_user_token_required": False,
            "accepted_token_profiles": [],
            "issued_token_state": "none",
            "token_type": "none",
            "token_issuer": "none",
            "token_audience": "none",
            "issued_token_profile": "player-bootstrap",
            "issued_token_audience": "player-bootstrap",
            "credential_source_context": "required_trusted_server_derived",
            "delegated_subject": "none_before_authentication",
            "required_live_checks": ["account_state_bootstrap_eligible"],
        }
        self.assertEqual(expected, {name: route[name] for name in expected})
        self.assertNotIn("http_route", route)

    def test_required_fields_use_snake_case(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        errors = []
        self.validator.validate_required_fields(document["routes"], errors)
        self.assertEqual([], errors)

        route = route_for(document, "account-service", "EnterPrivilegedControlWindow")
        route["required_fields"] = ["RequestedGlobalRole"]
        errors = []
        self.validator.validate_required_fields(document["routes"], errors)
        self.assertTrue(
            any("required_fields must use snake_case" in error for error in errors)
        )

    def test_operator_reference_issuance_requires_schema_pair_fields(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_fields = {
            "action_family_schema_id",
            "action_family_schema_version",
        }
        for route_name in (
            "IssueHumanOperatorAuthorizationReference",
            "IssueAutomationOperatorAuthorizationReference",
        ):
            with self.subTest(route_name=route_name):
                route = route_for(document, "account-service", route_name)
                self.assertTrue(expected_fields.issubset(set(route["required_fields"])))

        route = route_for(
            document, "account-service", "IssueHumanOperatorAuthorizationReference"
        )
        route["required_fields"].remove("action_family_schema_id")
        errors = validate_document(self.validator, document)
        self.assertIn(
            "account-service IssueHumanOperatorAuthorizationReference required_fields "
            "must include operator-reference fields: ['action_family_schema_id']",
            errors,
        )

    def test_automation_operator_issuance_is_non_moderation_only_until_published(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            baseline,
            "account-service",
            "IssueAutomationOperatorAuthorizationReference",
        )
        self.assertEqual("target_not_currently_routable", route["route_status"])
        self.assertEqual("non_moderation_only", route["branch_selector"])
        self.assertEqual("absent_only", route["action_category_policy"])
        mapping = route["action_family_schema_mapping"]
        self.assertEqual(
            ["action_family", "action_family_schema_id", "action_family_schema_version"],
            mapping["selector_fields"],
        )
        self.assertEqual([], mapping["entries"])
        self.assertEqual(
            "no_published_action_family_schema_pairs", mapping["entries_status"]
        )
        self.assertEqual(
            "reject_before_issuance", mapping["rejections"]["moderation"]
        )
        self.assertEqual(
            "correlation_only",
            route["moderation_identity_policy"]["control_plane_request_id"],
        )

        mutations = (
            (
                "branch selector allows moderation",
                lambda target: target.__setitem__("branch_selector", "any_action"),
                "branch_selector must be 'non_moderation_only'",
            ),
            (
                "action category is not absent-only",
                lambda target: target.__setitem__("action_category_policy", "optional"),
                "action_category_policy must be 'absent_only'",
            ),
            (
                "moderation mapping is allowed",
                lambda target: target["action_family_schema_mapping"]["rejections"]
                .__setitem__("moderation", "allow"),
                "action_family_schema_mapping.rejections must equal",
            ),
            (
                "concrete schema pair is published",
                lambda target: target["action_family_schema_mapping"]["entries"].append(
                    {
                        "action_family": "moderation",
                        "action_family_schema_id": "moderation-schema",
                        "action_family_schema_version": "v1",
                    }
                ),
                "action_family_schema_mapping.entries must remain empty",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutate(
                    route_for(
                        document,
                        "account-service",
                        "IssueAutomationOperatorAuthorizationReference",
                    )
                )
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_moderation_action_variants_require_operator_authorization_and_assurance(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for action_category in ("tenant_restriction", "platform_access_ban"):
            for field in ("current_operator_authorization", "role_assurance"):
                with self.subTest(action_category=action_category, field=field):
                    document = copy.deepcopy(baseline)
                    route = next(
                        route
                        for route in document["routes"]
                        if route.get("service") == "logging-admin-service"
                        and route.get("route") == "POST /moderation/actions"
                        and route.get("applicability", {}).get("action_category")
                        == action_category
                    )
                    if field == "current_operator_authorization":
                        route["required_live_checks"].remove(field)
                    else:
                        route.pop(field)
                    errors = []
                    self.validator.validate_moderation_action_route_variants(
                        document["routes"], errors
                    )
                    expected = (
                        "must require live check current_operator_authorization"
                        if field == "current_operator_authorization"
                        else "must declare role_assurance privileged_control_when_global_role"
                    )
                    self.assertTrue(
                        any(expected in error for error in errors),
                        (action_category, field, errors),
                    )

    def test_human_operator_issuance_scopes_fields_by_action_branch(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "IssueHumanOperatorAuthorizationReference"
        )
        self.assertNotIn("tenant_scope", route["required_fields"])
        self.assertEqual("action_category_or_absence", route["branch_selector"])
        branches = route["conditional_branches"]
        self.assertEqual(
            {"non_moderation", "tenant_restriction", "platform_access_ban"},
            set(branches),
        )
        non_moderation = branches["non_moderation"]
        self.assertEqual("action_category=absent", non_moderation["selector"])
        self.assertEqual("tenant", non_moderation["scope"])
        self.assertEqual(
            [
                "action_family",
                "action_family_schema_id",
                "action_family_schema_version",
                "tenant_scope",
            ],
            non_moderation["required_fields"],
        )
        self.assertEqual(
            {"tenant_role", "platformAdmin_global"},
            {
                branch["branch"]
                for branch in non_moderation["operator_authorization_branches"]
            },
        )
        self.assertEqual(
            [
                "action_family",
                "action_family_schema_id",
                "action_family_schema_version",
                "tenant_scope",
            ],
            branches["tenant_restriction"]["required_fields"],
        )
        self.assertEqual(
            {"tenant_role", "platformAdmin_global"},
            {
                branch["branch"]
                for branch in branches["tenant_restriction"][
                    "operator_authorization_branches"
                ]
            },
        )
        self.assertNotIn("operator_authorization_branches", route)
        platform = branches["platform_access_ban"]
        self.assertEqual(
            [
                "action_family",
                "action_family_schema_id",
                "action_family_schema_version",
                "target_account_id",
            ],
            platform["required_fields"],
        )
        self.assertEqual("action_category=platform_access_ban", platform["selector"])
        self.assertEqual("account", platform["scope"])
        self.assertEqual("account_scoped", platform["classification"])
        self.assertEqual(
            "explicit_target_account_id", platform["target_subject_binding"]
        )
        self.assertEqual(
            [
                "current_account_generation",
                "current_token_generation",
                "issuer_generation",
                "account_generation",
                "current_operator_roles",
                "current_global_role",
                "role_appropriate_assurance",
            ],
            platform["required_live_checks"],
        )
        self.assertEqual(
            [
                "target_tenant_generation",
                "tenant_generation",
                "membership_when_tenant_role",
                "membership_generation",
            ],
            platform["forbidden_live_checks"],
        )
        self.assertEqual(
            [
                "tenant_scope",
                "tenant_id",
                "target_tenant_generation",
                "membership_version_when_applicable",
            ],
            platform["forbidden_fields"],
        )

    def test_human_operator_issuance_branches_retain_common_schema_requirements(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for branch_name in (
            "non_moderation",
            "tenant_restriction",
            "platform_access_ban",
        ):
            with self.subTest(branch=branch_name):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                )
                route["conditional_branches"][branch_name]["required_fields"].remove(
                    "action_family_schema_id"
                )
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        f"conditional_branches.{branch_name}.required_fields must equal"
                        in error
                        for error in errors
                    ),
                    (branch_name, errors),
                )

    def test_human_operator_issuance_rejects_cross_scope_branch_drift(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "wrong branch selector",
                lambda route: route.__setitem__(
                    "branch_selector", "action_category"
                ),
                "branch_selector must be 'action_category_or_absence'",
            ),
            (
                "common tenant scope",
                lambda route: route["required_fields"].append("tenant_scope"),
                "tenant_scope must be branch-specific, not a common required field",
            ),
            (
                "platform tenant field",
                lambda route: route["conditional_branches"]["platform_access_ban"][
                    "required_fields"
                ].append("tenant_scope"),
                "conditional_branches.platform_access_ban.required_fields must equal",
            ),
            (
                "platform target tenant generation",
                lambda route: route["conditional_branches"]["platform_access_ban"][
                    "required_live_checks"
                ].append("target_tenant_generation"),
                "conditional_branches.platform_access_ban.required_live_checks must equal",
            ),
            (
                "platform membership evidence",
                lambda route: route["conditional_branches"]["platform_access_ban"][
                    "forbidden_fields"
                ].remove("membership_version_when_applicable"),
                "conditional_branches.platform_access_ban.forbidden_fields must equal",
            ),
            (
                "missing platform branch",
                lambda route: route["conditional_branches"].pop("platform_access_ban"),
                "conditional_branches must contain exactly",
            ),
            (
                "top-level operator branches",
                lambda route: route.__setitem__(
                    "operator_authorization_branches",
                    copy.deepcopy(
                        route["conditional_branches"]["tenant_restriction"][
                            "operator_authorization_branches"
                        ]
                    ),
                ),
                "operator_authorization_branches must be branch-specific",
            ),
            (
                "platform operator branches",
                lambda route: route["conditional_branches"]["platform_access_ban"].__setitem__(
                    "operator_authorization_branches",
                    copy.deepcopy(
                        route["conditional_branches"]["tenant_restriction"][
                            "operator_authorization_branches"
                        ]
                    ),
                ),
                "platform_access_ban branch must not declare operator_authorization_branches",
            ),
            (
                "missing non-moderation branch",
                lambda route: route["conditional_branches"].pop("non_moderation"),
                "conditional_branches must contain exactly",
            ),
            (
                "wrong non-moderation selector",
                lambda route: route["conditional_branches"]["non_moderation"].__setitem__(
                    "selector", "action_category=tenant_restriction"
                ),
                "conditional_branches.non_moderation must declare selector='action_category=absent'",
            ),
            (
                "wrong non-moderation scope",
                lambda route: route["conditional_branches"]["non_moderation"].__setitem__(
                    "scope", "account"
                ),
                "conditional_branches.non_moderation must declare scope='tenant'",
            ),
            (
                "missing non-moderation tenant generation",
                lambda route: route["conditional_branches"]["non_moderation"][
                    "operator_authorization_branches"
                ][0]["required_live_checks"].remove("tenant_generation"),
                "conditional_branches.non_moderation operator_authorization_branches[0].required_live_checks must equal",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                )
                mutate(route)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_human_operator_shared_branch_fields_reject_drift(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "missing non-moderation branch",
                lambda branch_fields: branch_fields.pop("non_moderation"),
                "branch_fields must contain exactly",
            ),
            (
                "wrong non-moderation selector",
                lambda branch_fields: branch_fields["non_moderation"].__setitem__(
                    "selector", "action_category=tenant_restriction"
                ),
                "branch_fields.non_moderation.selector must equal",
            ),
            (
                "wrong tenant restriction required field",
                lambda branch_fields: branch_fields["tenant_restriction"].__setitem__(
                    "required", ["target_account_id"]
                ),
                "branch_fields.tenant_restriction.required must equal",
            ),
            (
                "wrong platform access ban forbidden field",
                lambda branch_fields: branch_fields["platform_access_ban"].__setitem__(
                    "forbidden", ["tenant_scope"]
                ),
                "branch_fields.platform_access_ban.forbidden must equal",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                branch_fields = document["operator_delegation"]["issuance_paths"][
                    "human"
                ]["bindings"]["branch_fields"]
                mutate(branch_fields)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_moderation_operator_issuance_uses_dedicated_mutation_identities(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "IssueHumanOperatorAuthorizationReference"
        )
        self.assertEqual(
            ["action_family", "action_family_schema_id", "action_family_schema_version"],
            route["required_fields"],
        )
        self.assertEqual(
            ["action_family", "action_family_schema_id", "action_family_schema_version"],
            route["mutation_identity_selector"]["selector_fields"],
        )
        self.assertEqual(
            "operator_delegation.issuance_paths.human.bindings."
            "mutation_identity_selector.mapping",
            route["mutation_identity_selector"]["mapping_ref"],
        )
        selector_mapping = document["operator_delegation"]["issuance_paths"][
            "human"
        ]["bindings"]["mutation_identity_selector"]["mapping"]
        self.assertEqual(
            ["action_family", "action_family_schema_id", "action_family_schema_version"],
            selector_mapping["key_fields"],
        )
        self.assertEqual([], selector_mapping["entries"])
        self.assertEqual(
            "no_published_action_family_schema_pairs",
            selector_mapping["entries_status"],
        )
        self.assertEqual(
            {
                "unknown": "reject_before_issuance",
                "duplicate": "reject_before_issuance",
                "ambiguous": "reject_before_issuance",
                "mismatched": "reject_before_issuance",
            },
            selector_mapping["rejections"],
        )
        self.assertEqual(
            {
                "non_moderation",
                "moderation_policy_intent",
                "moderation_owner_enforcement",
            },
            set(route["mutation_identity_selector"]["alternatives"]),
        )
        self.assertEqual(
            "policy_intent_request_id",
            route["mutation_identity_selector"]["alternatives"][
                "moderation_policy_intent"
            ]["request_identity"],
        )
        self.assertEqual(
            "owner_enforcement_request_id",
            route["mutation_identity_selector"]["alternatives"][
                "moderation_owner_enforcement"
            ]["request_identity"],
        )
        identity_contract = document["operator_delegation"]["issuance_idempotency"]
        self.assertEqual(
            "control_plane_request_id",
            identity_contract["non_moderation_key"][0],
        )
        self.assertEqual(
            {
                "policy_intent",
                "owner_enforcement",
            },
            set(identity_contract["moderation_keys"]),
        )
        self.assertEqual(
            {
                "policy_intent_request_id",
                "owner_enforcement_request_id",
            },
            {
                branch["request_identity"]
                for branch in identity_contract["moderation_keys"].values()
            },
        )
        for branch in identity_contract["moderation_keys"].values():
            self.assertEqual("correlation_only", branch["control_plane_request_id"])
            self.assertNotIn("control_plane_request_id", branch["key"])

    def test_moderation_operator_issuance_rejects_identity_aliasing_or_omission(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "request policy intent aliases control plane",
                lambda contract: contract["mutation_identity_selector"][
                    "alternatives"
                ]["moderation_policy_intent"].__setitem__(
                    "request_identity", "control_plane_request_id"
                ),
                "mutation_identity_selector.alternatives.moderation_policy_intent.request_identity must equal",
                "route",
            ),
            (
                "request owner identity omitted",
                lambda contract: contract["mutation_identity_selector"][
                    "alternatives"
                ].pop("moderation_owner_enforcement"),
                "mutation_identity_selector.alternatives must contain exactly",
                "route",
            ),
            (
                "global policy intent aliases control plane",
                lambda contract: contract["moderation_keys"]["policy_intent"].__setitem__(
                    "request_identity", "control_plane_request_id"
                ),
                "must equal 'policy_intent_request_id'",
                "issuance",
            ),
            (
                "owner key uses control plane",
                lambda contract: contract["moderation_keys"]["owner_enforcement"][
                    "key"
                ].append("control_plane_request_id"),
                "must not use correlation-only control_plane_request_id",
                "issuance",
            ),
            (
                "appeal identity branch",
                lambda contract: contract["moderation_keys"].__setitem__(
                    "appeal_submission",
                    {
                        "request_identity": "appeal_submission_request_id",
                        "digest": "mutation_digest",
                        "key": ["appeal_submission_request_id"],
                        "control_plane_request_id": "correlation_only",
                    },
                ),
                "moderation_keys must contain exactly",
                "issuance",
            ),
        )
        for mutation_name, mutate, expected_error, target in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                )
                contract = (
                    route
                    if target == "route"
                    else document["operator_delegation"]["issuance_idempotency"]
                )
                mutate(contract)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_moderation_operator_issuance_rejects_mismatched_or_extra_selector_fields(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "non-moderation digest aliases owner enforcement",
                "non_moderation",
                "digest",
                "owner_enforcement_digest",
            ),
            (
                "policy intent digest aliases owner enforcement",
                "moderation_policy_intent",
                "digest",
                "owner_enforcement_digest",
            ),
            (
                "owner enforcement identity aliases policy intent",
                "moderation_owner_enforcement",
                "request_identity",
                "policy_intent_request_id",
            ),
            (
                "policy intent accepts owner digest field",
                "moderation_policy_intent",
                "owner_enforcement_digest",
                "owner-enforcement-digest",
            ),
        )
        for mutation_name, branch_name, field, value in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                )
                alternative = route["mutation_identity_selector"]["alternatives"][
                    branch_name
                ]
                alternative[field] = value
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        f"mutation_identity_selector.alternatives.{branch_name}"
                        in error
                        for error in errors
                    ),
                    (mutation_name, errors),
                )

    def test_moderation_operator_issuance_rejects_missing_selector_pair_fields(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            ("non_moderation", "control_plane_request_id"),
            ("moderation_policy_intent", "digest"),
            ("moderation_owner_enforcement", "digest"),
        )
        for branch_name, field in mutations:
            with self.subTest(branch=branch_name, field=field):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                )
                route["mutation_identity_selector"]["alternatives"][
                    branch_name
                ].pop(field)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        f"mutation_identity_selector.alternatives.{branch_name} "
                        "must contain exactly"
                        in error
                        for error in errors
                    ),
                    (branch_name, field, errors),
                )

    def test_operator_issuance_selector_mapping_rejects_unknown_or_ambiguous_entries(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        valid_entry = {
            "action_family": "fixture-family",
            "action_family_schema_id": "fixture-schema",
            "action_family_schema_version": "v1",
            "identity_alternative": "non_moderation",
        }
        mutations = (
            (
                "unknown alternative",
                lambda mapping: mapping["entries"].append(
                    {**valid_entry, "identity_alternative": "unknown"}
                ),
                "identity_alternative must name exactly one",
            ),
            (
                "duplicate exact selector key",
                lambda mapping: mapping["entries"].extend(
                    [valid_entry, dict(valid_entry)]
                ),
                "duplicates selector key",
            ),
            (
                "missing exact schema version",
                lambda mapping: mapping["entries"].append(
                    {
                        key: value
                        for key, value in valid_entry.items()
                        if key != "action_family_schema_version"
                    }
                ),
                "must contain exactly",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mapping = document["operator_delegation"]["issuance_paths"]["human"][
                    "bindings"
                ]["mutation_identity_selector"]["mapping"]
                mutate(mapping)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_operator_issuance_selector_mapping_requires_exact_selector_contract(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "selector fields omit schema pair",
                "selector",
                lambda selector: selector.__setitem__("selector_fields", ["action_family"]),
                "selector_fields must equal",
            ),
            (
                "mapping reference points elsewhere",
                "selector",
                lambda selector: selector.__setitem__("mapping_ref", "route-local"),
                "mapping_ref must equal",
            ),
            (
                "unknown values are not rejected",
                "mapping",
                lambda mapping: mapping["rejections"].__setitem__("unknown", "allow"),
                "rejections must equal",
            ),
        )
        for mutation_name, target, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                )
                if target == "selector":
                    mutate(route["mutation_identity_selector"])
                else:
                    mapping = document["operator_delegation"]["issuance_paths"]["human"][
                        "bindings"
                    ]["mutation_identity_selector"]["mapping"]
                    mutate(mapping)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_operator_issuance_selector_mapping_rejects_published_or_open_drift(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        valid_entry = {
            "action_family": "fixture-family",
            "action_family_schema_id": "fixture-schema",
            "action_family_schema_version": "v1",
            "identity_alternative": "non_moderation",
        }
        mutations = (
            (
                "non-empty published registry",
                lambda document: (
                    document["operator_delegation"]["issuance_paths"]["human"][
                        "bindings"
                    ]["mutation_identity_selector"]["mapping"]["entries"].append(
                        valid_entry
                    ),
                    document["operator_delegation"]["issuance_paths"]["human"][
                        "bindings"
                    ]["mutation_identity_selector"]["mapping"].__setitem__(
                        "entries_status", "published_action_family_schema_pairs"
                    ),
                ),
                "entries must remain empty",
            ),
            (
                "empty registry claims published",
                lambda document: document["operator_delegation"]["issuance_paths"][
                    "human"
                ]["bindings"]["mutation_identity_selector"]["mapping"].__setitem__(
                    "entries_status", "published_action_family_schema_pairs"
                ),
                "entries_status must be",
            ),
            (
                "issuance route is current",
                lambda document: route_for(
                    document,
                    "account-service",
                    "IssueHumanOperatorAuthorizationReference",
                ).__setitem__("route_status", "current_openapi_operator_surface"),
                "route_status must remain",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutate(document)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_operator_issuance_selector_mapping_rejects_nonempty_entries_without_status_noise(
        self,
    ):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mapping = document["operator_delegation"]["issuance_paths"]["human"][
            "bindings"
        ]["mutation_identity_selector"]["mapping"]
        mapping["entries"].append(
            {
                "action_family": "fixture-family",
                "action_family_schema_id": "fixture-schema",
                "action_family_schema_version": "v1",
                "identity_alternative": "non_moderation",
            }
        )
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            sum("entries must remain empty" in error for error in errors),
        )
        self.assertFalse(
            any("entries_status must be" in error for error in errors),
            errors,
        )

    def test_operator_issuance_selector_mapping_rejects_ambiguous_or_mismatched_declarations(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        valid_entry = {
            "action_family": "fixture-family",
            "action_family_schema_id": "fixture-schema",
            "action_family_schema_version": "v1",
            "identity_alternative": "non_moderation",
        }
        mutations = (
            (
                "same tuple selects two alternatives",
                lambda mapping: (
                    mapping["entries"].extend(
                        [
                            valid_entry,
                            {
                                **valid_entry,
                                "identity_alternative": "moderation_policy_intent",
                            },
                        ]
                    ),
                    mapping.__setitem__(
                        "entries_status", "published_action_family_schema_pairs"
                    ),
                ),
                "duplicates selector key",
            ),
            (
                "selector key declaration is mismatched",
                lambda mapping: mapping.__setitem__(
                    "key_fields",
                    [
                        "action_family_schema_id",
                        "action_family",
                        "action_family_schema_version",
                    ],
                ),
                "key_fields must equal",
            ),
        )
        for mutation_name, mutate, expected_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mapping = document["operator_delegation"]["issuance_paths"]["human"][
                    "bindings"
                ]["mutation_identity_selector"]["mapping"]
                mutate(mapping)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    (mutation_name, errors),
                )

    def test_operator_reference_issuance_missing_required_fields_has_one_diagnostic(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "IssueHumanOperatorAuthorizationReference"
        )
        route.pop("required_fields")

        errors = validate_document(self.validator, document)

        self.assertEqual(
            1,
            errors.count(
                "account-service IssueHumanOperatorAuthorizationReference "
                "required_fields must include operator-reference fields: "
                "['action_family', 'action_family_schema_id', "
                "'action_family_schema_version']"
            ),
        )
        self.assertFalse(
            any(
                "account-service IssueHumanOperatorAuthorizationReference "
                "required_fields must be a list of strings" in error
                for error in errors
            )
        )

    def test_human_operator_issuance_rejects_missing_forwarded_token_freshness_in_every_effective_branch(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        effective_branches = (
            ("non_moderation", 0),
            ("non_moderation", 1),
            ("tenant_restriction", 0),
            ("tenant_restriction", 1),
            ("platform_access_ban", None),
        )
        for branch_name, nested_index in effective_branches:
            for freshness_check in (
                "current_account_generation",
                "current_token_generation",
            ):
                with self.subTest(
                    branch=branch_name,
                    nested_index=nested_index,
                    check=freshness_check,
                ):
                    document = copy.deepcopy(baseline)
                    route = route_for(
                        document,
                        "account-service",
                        "IssueHumanOperatorAuthorizationReference",
                    )
                    branch = route["conditional_branches"][branch_name]
                    if nested_index is None:
                        branch["required_live_checks"].remove(freshness_check)
                    else:
                        branch["operator_authorization_branches"][nested_index][
                            "required_live_checks"
                        ].remove(freshness_check)
                    errors = validate_document(self.validator, document)
                    self.assertTrue(
                        any(
                            "required_live_checks must equal" in error
                            for error in errors
                        ),
                        (branch_name, nested_index, freshness_check, errors),
                    )

    def test_unavailable_authority_uses_one_canonical_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        entitlement_route = route_for(document, "game-session-service", "REALMS")
        self.assertIn(
            "ENTITLEMENT_UNAVAILABLE",
            entitlement_route["canonical_errors"]["any_of"],
        )
        self.assertNotIn(
            "ENTITLEMENT_UNAVAILABLE",
            self.validator.UNAVAILABLE_AUTHORITY_ERROR_ALIASES,
        )
        errors = []
        self.validator.validate_authority_unavailable_outcomes(
            document["routes"], errors
        )
        self.assertEqual([], errors)
        for route_name in (
            "IssueConnectToken",
            "CommitTenantCapacityAdmission",
            "BillingArtifactsTenant",
            "BillingArtifactsCrossTenant",
        ):
            with self.subTest(route_name=route_name):
                route = route_for(document, "account-service", route_name)
                self.assertIn("AUTH_UNAVAILABLE", route["canonical_errors"]["any_of"])

        route = route_for(document, "account-service", "BillingArtifactsTenant")
        route["canonical_errors"]["any_of"] = ["MEMBERSHIP_AUTH_UNAVAILABLE"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "must use AUTH_UNAVAILABLE instead of unavailable-authority aliases"
                in error
                for error in errors
            )
        )

    def test_privileged_control_entry_route_establishes_the_window(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "EnterPrivilegedControlWindow")
        bootstrap = document["elevation_contracts"]["privileged_control"][
            "bootstrap_exemption"
        ]
        self.assertEqual("establishes_window", route["privileged_control"])
        self.assertEqual(
            "account-service/EnterPrivilegedControlWindow", bootstrap["route"]
        )
        self.assertFalse(bootstrap["requires_existing_window"])

    def test_privileged_control_entry_route_rejects_existing_window_requirement(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["elevation_contracts"]["privileged_control"]["bootstrap_exemption"][
            "requires_existing_window"
        ] = True
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "privileged_control bootstrap exemption must not require an existing window"
                in error
                for error in errors
            )
        )

    def test_invalid_privileged_control_does_not_cascade(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "EnterPrivilegedControlWindow")
        route["privileged_control"] = "unsupported"
        errors = []
        self.validator.validate_elevation_bootstrap(
            document, document["routes"], errors
        )
        self.assertEqual(
            [
                (
                    "account-service EnterPrivilegedControlWindow privileged_control "
                    "must be one of ['establishes_window', 'not_required', 'required']"
                )
            ],
            errors,
        )

    def test_recovery_routes_use_canonical_account_generation_field(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for classification, expected_credential in (
            ("pending_deletion_scoped", "pending-deletion-access"),
            ("security_lock_export_scoped", "security-lock-export"),
        ):
            with self.subTest(classification=classification):
                document = copy.deepcopy(baseline)
                recovery_routes = [
                    route
                    for route in document["routes"]
                    if route.get("classification") == classification
                ]
                self.assertTrue(recovery_routes)
                for route in recovery_routes:
                    self.assertEqual([], route["accepted_token_profiles"])
                    self.assertEqual(
                        [expected_credential], route["accepted_credentials"]
                    )
                    self.assertEqual("none", route["token_type"])
                    self.assertEqual("none", route["token_issuer"])
                    self.assertEqual("none", route["token_audience"])
                    self.assertFalse(route["account_authority_generation_applies"])
                    self.assertFalse(
                        route["tenant_billing_authority_generation_applies"]
                    )
                    self.assertFalse(
                        route["membership_authority_generation_applies"]
                    )

                route = recovery_routes[0]
                route["account_generation_applies"] = route.pop(
                    "account_authority_generation_applies"
                )
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "must use account_authority_generation_applies" in error
                        for error in errors
                    )
                )

    def test_pending_deletion_routes_disable_issuer_authority_generation(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        pending_routes = [
            route
            for route in baseline["routes"]
            if route.get("classification") == "pending_deletion_scoped"
            and self.validator.route_set_key(route)
            in self.validator.ACCOUNT_EXPORT_ROUTE_ACTION_FAMILIES
        ]
        self.assertTrue(pending_routes)
        self.assertTrue(
            all(
                route["issuer_authority_generation_applies"] is False
                for route in pending_routes
            )
        )

        document = copy.deepcopy(baseline)
        route = next(
            route
            for route in document["routes"]
            if route.get("classification") == "pending_deletion_scoped"
        )
        route["issuer_authority_generation_applies"] = True
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "pending_deletion_scoped routes must set "
                "issuer_authority_generation_applies=false" in error
                for error in errors
            )
        )

    def test_security_lock_export_routes_require_bounded_credentials_and_generations(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        security_routes = [
            route
            for route in baseline["routes"]
            if route.get("classification") == "security_lock_export_scoped"
        ]
        self.assertEqual(3, len(security_routes))
        for route in security_routes:
            self.assertEqual([], route["accepted_token_profiles"])
            self.assertEqual(
                ["security-lock-export"], route["accepted_credentials"]
            )
            for field in self.validator.SECURITY_LOCK_EXPORT_GENERATION_FIELDS:
                self.assertFalse(route[field])

        for security_route_position in range(len(security_routes)):
            for field in self.validator.SECURITY_LOCK_EXPORT_GENERATION_FIELDS:
                for mutation_name, mutate in (
                    ("missing", lambda route, field=field: route.pop(field)),
                    ("true", lambda route, field=field: route.__setitem__(field, True)),
                ):
                    with self.subTest(
                        route_position=security_route_position,
                        field=field,
                        mutation=mutation_name,
                    ):
                        document = copy.deepcopy(baseline)
                        mutated_routes = [
                            route
                            for route in document["routes"]
                            if route.get("classification")
                            == "security_lock_export_scoped"
                        ]
                        mutate(mutated_routes[security_route_position])
                        errors = []
                        self.validator.validate_recovery_export_generation(
                            mutated_routes[security_route_position],
                            self.validator.route_label(
                                mutated_routes[security_route_position]
                            ),
                            errors,
                        )
                        self.assertTrue(
                            any(
                                f"security_lock_export_scoped routes must set {field}=false"
                                in error
                                for error in errors
                            )
                        )

            for mutation_name, mutate, expected_error in (
                (
                    "token profile",
                    lambda route: route.__setitem__(
                        "accepted_token_profiles", ["control-ui"]
                    ),
                    "security_lock_export_scoped routes must set accepted_token_profiles=[]",
                ),
                (
                    "credential",
                    lambda route: route.__setitem__(
                        "accepted_credentials", ["pending-deletion-access"]
                    ),
                    "security_lock_export_scoped routes must accept only security-lock-export",
                ),
                (
                    "additional credential",
                    lambda route: route["accepted_credentials"].append(
                        "pending-deletion-access"
                    ),
                    "security_lock_export_scoped routes must accept only security-lock-export",
                ),
            ):
                with self.subTest(
                    route_position=security_route_position, mutation=mutation_name
                ):
                    document = copy.deepcopy(baseline)
                    mutated_routes = [
                        route
                        for route in document["routes"]
                        if route.get("classification")
                        == "security_lock_export_scoped"
                    ]
                    mutate(mutated_routes[security_route_position])
                    errors = []
                    self.validator.validate_recovery_export_generation(
                        mutated_routes[security_route_position],
                        self.validator.route_label(
                            mutated_routes[security_route_position]
                        ),
                        errors,
                    )
                    self.assertTrue(any(expected_error in error for error in errors))

    def test_pending_deletion_generation_exception_has_bounded_negative_proof(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        self.assertNotIn(
            "pending_deletion_scoped",
            document["tenant_generation_policy"]["exception_allowlist"],
        )
        exception = document["tenant_generation_policy"][
            "no_target_tenant_classifications"
        ]["pending_deletion_scoped"]
        self.assertFalse(exception["target_tenant_generation"])
        self.assertEqual(
            "pending_deletion_credential_only", exception["generation_behavior"]
        )
        self.assertIn("pending_deletion_state", exception["required_authority"])
        self.assertTrue(exception["contract_justification"])
        self.assertEqual(
            "denied_by_pending_deletion_credential_contract",
            exception["target_tenant_generation_advance_behavior"],
        )
        self.assertIn(
            "pending_deletion_route_denied_after_target_tenant_generation_advance",
            exception["negative_proof"]["required"],
        )

        exception.pop("contract_justification")
        errors = validate_document(self.validator, document)
        self.assertIn(
            "tenant_generation_policy.no_target_tenant_classifications."
            "pending_deletion_scoped must declare a bounded contract_justification",
            errors,
        )

    def test_pending_deletion_routes_require_action_family_live_check(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        pending_routes = [
            route
            for route in baseline["routes"]
            if route.get("classification") == "pending_deletion_scoped"
        ]
        self.assertEqual(
            self.validator.PENDING_DELETION_ACTION_FAMILIES,
            {route["action_family"] for route in pending_routes},
        )
        self.assertEqual(
            len(self.validator.PENDING_DELETION_ACTION_FAMILIES),
            len(pending_routes),
        )

        for route in pending_routes:
            action_family = route["action_family"]
            route_position = route_index(baseline, route)
            with self.subTest(action_family=action_family):
                self.assertIn(
                    "pending_deletion_action_family",
                    route["required_live_checks"],
                )

                document = copy.deepcopy(baseline)
                mutated_route = document["routes"][route_position]
                mutated_route["required_live_checks"].remove(
                    "pending_deletion_action_family"
                )
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"routes[{route_index(document, mutated_route)}] "
                    f"{self.validator.route_label(mutated_route)} {action_family} "
                    "must require live check pending_deletion_action_family",
                    errors,
                )

    def test_pending_deletion_export_action_families_are_exact(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        pending_routes = [
            route
            for route in baseline["routes"]
            if route.get("classification") == "pending_deletion_scoped"
            and self.validator.route_set_key(route)
            in self.validator.ACCOUNT_EXPORT_ROUTE_ACTION_FAMILIES
        ]
        self.assertEqual(
            self.validator.PENDING_DELETION_EXPORT_ACTION_FAMILIES,
            {route["action_family"] for route in pending_routes},
        )
        self.assertEqual(
            set(self.validator.ACCOUNT_EXPORT_ROUTE_ACTION_FAMILIES.values()),
            self.validator.PENDING_DELETION_EXPORT_ACTION_FAMILIES,
        )
        self.assertEqual(
            len(self.validator.PENDING_DELETION_EXPORT_ACTION_FAMILIES),
            len(pending_routes),
        )
        self.assertEqual(
            len(pending_routes),
            len({route["action_family"] for route in pending_routes}),
        )

        for mutation_name, mutate in (
            ("missing", lambda route: route.pop("action_family")),
            (
                "duplicate",
                lambda route: route.__setitem__("action_family", "export_status"),
            ),
            (
                "unexpected",
                lambda route: route.__setitem__("action_family", "unexpected"),
            ),
        ):
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutated_route = next(
                    route
                    for route in document["routes"]
                    if route.get("classification") == "pending_deletion_scoped"
                    and route.get("action_family") == "export_content"
                )
                mutate(mutated_route)
                errors = []
                self.validator.validate_account_export_routes(
                    document["routes"], errors
                )
                self.assertIn(
                    "pending_deletion_scoped routes must declare exactly "
                    "action_family set ['export_content', 'export_initiate', "
                    "'export_status']",
                    errors,
                )
                if mutation_name == "duplicate":
                    self.assertIn(
                        "pending_deletion_scoped account export routes must declare "
                        "unique action_family values",
                        errors,
                    )

    def test_character_routes_are_distinct_pre_play_operations(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        self.assertEqual(
            ["none"],
            baseline["selected_character_requirement_vocabulary"],
        )
        malformed_vocabulary = copy.deepcopy(baseline)
        malformed_vocabulary["selected_character_requirement_vocabulary"] = [
            "not_applicable"
        ]
        self.assertTrue(
            any(
                "selected_character_requirement_vocabulary must declare exactly"
                in error
                for error in validate_document(self.validator, malformed_vocabulary)
            )
        )
        for identity, expected_contract in self.validator.CHARACTER_ROUTE_CONTRACTS.items():
            with self.subTest(route=identity[1]):
                route = route_for(baseline, *identity)
                self.assertEqual(
                    expected_contract,
                    {
                        field: route[field]
                        for field in expected_contract
                    },
                )

        for identity in self.validator.CHARACTER_ROUTE_CONTRACTS:
            with self.subTest(
                route=identity[1], field="selected_character_requirement"
            ):
                document = copy.deepcopy(baseline)
                route = route_for(document, *identity)
                route["selected_character_requirement"] = "required"
                errors = []
                self.validator.validate_character_routes(document["routes"], errors)
                self.assertIn(
                    f"{self.validator.route_label(route)} must declare "
                    "selected_character_requirement=none",
                    errors,
                )

        for identity in self.validator.CHARACTER_ROUTE_CONTRACTS:
            with self.subTest(route=identity[1], field="gameplay_binding"):
                document = copy.deepcopy(baseline)
                route = route_for(document, *identity)
                route["gameplay_binding"] = "performed"
                errors = []
                self.validator.validate_character_routes(document["routes"], errors)
                self.assertIn(
                    f"{self.validator.route_label(route)} must declare "
                    "gameplay_binding=not_performed",
                    errors,
                )

    def test_security_lock_export_classification_and_binding_contract_is_exact(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        rule = document["classification_rules"]["security_lock_export_scoped"]
        self.assertEqual(
            ["accountId", "recoveryCaseId"], rule["subject_binding"]
        )
        self.assertEqual(
            "AUTH_SESSION_REVOKED",
            rule["failure_mapping"][
                "credential_account_or_recovery_binding_mismatch"
            ],
        )
        self.assertEqual(
            "PERMISSION_DENIED",
            rule["failure_mapping"]["export_operation_or_job_binding_mismatch"],
        )
        self.assertEqual(
            {
                "export_initiate": {
                    "required": ["accountId", "recoveryCaseId", "exportId"],
                    "comparison": "create_and_attach_exact",
                },
                "export_status": {
                    "required": ["accountId", "recoveryCaseId", "exportId"],
                    "comparison": "exact",
                },
                "export_content": {
                    "required": ["accountId", "recoveryCaseId", "exportId"],
                    "comparison": "exact_completed_operation",
                },
            },
            rule["export_operation_binding"],
        )
        mutated = copy.deepcopy(document)
        mutated["classification_rules"]["security_lock_export_scoped"][
            "export_operation_binding"
        ]["export_status"]["comparison"] = "exact_completed_operation"
        self.assertTrue(
            any(
                "export_operation_binding must declare action-family-specific bindings"
                in error
                for error in validate_document(self.validator, mutated)
            )
        )

    def test_security_lock_export_initiation_credential_consumption_is_bounded(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        export_routes = {
            route["action_family"]: route
            for route in document["routes"]
            if route.get("classification") == "security_lock_export_scoped"
        }
        initiation = export_routes["export_initiate"]
        self.assertEqual(
            "bounded_expiring_export_operation_access",
            initiation["credential_use"],
        )
        self.assertEqual(
            {
                "initiation": "only_when_accepting_new_request_id",
                "exact_request_id_and_digest_retry": (
                    "replay_stored_operation_without_reconsuming"
                ),
                "status_and_content": (
                    "same_bounded_expiring_credential_valid_until_expiry"
                ),
            },
            initiation["credential_consumption"],
        )
        for action_family in ("export_status", "export_content"):
            with self.subTest(action_family=action_family):
                self.assertEqual(
                    "bounded_expiring_export_operation_access",
                    export_routes[action_family]["credential_use"],
                )

    def test_security_lock_export_negative_proof_mutations_are_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        security_lock_exception = document["tenant_generation_policy"][
            "no_target_tenant_classifications"
        ]["security_lock_export_scoped"]
        self.assertEqual(
            "remains_bound_to_exact_recovery_export_lifecycle",
            security_lock_exception["target_tenant_generation_advance_behavior"],
        )
        self.assertEqual(
            self.validator.SECURITY_LOCK_EXPORT_NEGATIVE_PROOF,
            set(security_lock_exception["negative_proof"]["required"]),
        )
        self.assertIn(
            "security_lock_export_remains_bound_after_target_tenant_generation_advance",
            security_lock_exception["negative_proof"]["required"],
        )
        self.assertEqual([], validate_document(self.validator, document))

        for proof_name in self.validator.SECURITY_LOCK_EXPORT_NEGATIVE_PROOF:
            with self.subTest(proof=proof_name):
                mutated = copy.deepcopy(document)
                proof = mutated["tenant_generation_policy"][
                    "no_target_tenant_classifications"
                ]["security_lock_export_scoped"]["negative_proof"]["required"]
                proof.remove(proof_name)
                errors = validate_document(self.validator, mutated)
                self.assertTrue(
                    any(
                        "security_lock_export_scoped must declare exactly the bounded "
                        "security-lock export negative proof requirements" in error
                        for error in errors
                    )
                )

        for mutation_name, mutate in (
            ("extra proof", lambda proof: proof.append("unexpected_proof")),
            ("duplicate proof", lambda proof: proof.append(proof[0])),
        ):
            with self.subTest(mutation=mutation_name):
                mutated = copy.deepcopy(document)
                proof = mutated["tenant_generation_policy"][
                    "no_target_tenant_classifications"
                ]["security_lock_export_scoped"]["negative_proof"]["required"]
                mutate(proof)
                errors = validate_document(self.validator, mutated)
                self.assertTrue(
                    any(
                        "security_lock_export_scoped must declare exactly the bounded "
                        "security-lock export negative proof requirements" in error
                        for error in errors
                    )
                )

    def test_security_lock_export_action_families_are_exact(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        security_routes = [
            route
            for route in baseline["routes"]
            if route.get("classification") == "security_lock_export_scoped"
        ]
        self.assertEqual(
            self.validator.SECURITY_LOCK_EXPORT_ACTION_FAMILIES,
            {route["action_family"] for route in security_routes},
        )
        self.assertEqual(
            set(self.validator.ACCOUNT_EXPORT_ROUTE_ACTION_FAMILIES.values()),
            self.validator.SECURITY_LOCK_EXPORT_ACTION_FAMILIES,
        )
        self.assertEqual(
            len(self.validator.SECURITY_LOCK_EXPORT_ACTION_FAMILIES),
            len(security_routes),
        )

        for mutation_name, mutate in (
            ("missing", lambda route: route.pop("action_family")),
            (
                "duplicate",
                lambda route: route.__setitem__("action_family", "export_status"),
            ),
            (
                "unexpected",
                lambda route: route.__setitem__("action_family", "unexpected"),
            ),
        ):
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutated_route = next(
                    route
                    for route in document["routes"]
                    if route.get("classification") == "security_lock_export_scoped"
                    and route.get("action_family") == "export_content"
                )
                mutate(mutated_route)
                errors = []
                self.validator.validate_account_export_routes(
                    document["routes"], errors
                )
                self.assertIn(
                    "security_lock_export_scoped routes must declare exactly "
                    "action_family set ['export_content', 'export_initiate', "
                    "'export_status']",
                    errors,
                )

    def test_security_lock_action_family_cardinality_is_scoped_to_account_exports(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        unrelated = copy.deepcopy(
            next(
                route
                for route in baseline["routes"]
                if route.get("classification") == "security_lock_export_scoped"
            )
        )
        unrelated["route"] = "SecurityLockRecoveryAudit"
        unrelated["action_family"] = "recovery_audit"
        baseline["routes"].append(unrelated)
        errors = []
        self.validator.validate_account_export_routes(baseline["routes"], errors)
        self.assertNotIn(
            "security_lock_export_scoped routes must declare exactly action_family "
            "set ['export_content', 'export_initiate', 'export_status']",
            errors,
        )

    def test_security_lock_export_routes_require_action_family_live_check(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        security_routes = [
            route
            for route in baseline["routes"]
            if route.get("classification") == "security_lock_export_scoped"
        ]
        for route in security_routes:
            self.assertIn(
                "security_lock_export_action_family", route["required_live_checks"]
            )

        for action_family in self.validator.SECURITY_LOCK_EXPORT_ACTION_FAMILIES:
            with self.subTest(action_family=action_family):
                document = copy.deepcopy(baseline)
                mutated_route = next(
                    route
                    for route in document["routes"]
                    if route.get("classification") == "security_lock_export_scoped"
                    and route.get("action_family") == action_family
                )
                mutated_route["required_live_checks"].remove(
                    "security_lock_export_action_family"
                )
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"routes[{route_index(document, mutated_route)}] "
                    f"{self.validator.route_label(mutated_route)} is missing "
                    "no-target authority checks: "
                    "['security_lock_export_action_family']",
                    errors,
                )

    def test_recovery_export_bindings_are_exact_by_class_and_action_family(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_routes = {
            (
                "security_lock_export_scoped",
                "export_initiate",
            ): {
                "credential_binding": self.validator.SECURITY_LOCK_EXPORT_CREDENTIAL_BINDING,
                "export_operation_binding": self.validator.SECURITY_LOCK_EXPORT_OPERATION_BINDINGS[
                    "export_initiate"
                ],
            },
            (
                "security_lock_export_scoped",
                "export_status",
            ): {
                "credential_binding": self.validator.SECURITY_LOCK_EXPORT_CREDENTIAL_BINDING,
                "export_operation_binding": self.validator.SECURITY_LOCK_EXPORT_OPERATION_BINDINGS[
                    "export_status"
                ],
            },
            (
                "security_lock_export_scoped",
                "export_content",
            ): {
                "credential_binding": self.validator.SECURITY_LOCK_EXPORT_CREDENTIAL_BINDING,
                "export_operation_binding": self.validator.SECURITY_LOCK_EXPORT_OPERATION_BINDINGS[
                    "export_content"
                ],
            },
            (
                "pending_deletion_scoped",
                "export_initiate",
            ): {
                "export_operation_binding": self.validator.PENDING_DELETION_EXPORT_OPERATION_BINDINGS[
                    "export_initiate"
                ],
            },
            (
                "pending_deletion_scoped",
                "export_status",
            ): {
                "export_operation_binding": self.validator.PENDING_DELETION_EXPORT_OPERATION_BINDINGS[
                    "export_status"
                ],
            },
            (
                "pending_deletion_scoped",
                "export_content",
            ): {
                "export_operation_binding": self.validator.PENDING_DELETION_EXPORT_OPERATION_BINDINGS[
                    "export_content"
                ],
            },
        }

        for (classification, action_family), expected_bindings in expected_routes.items():
            with self.subTest(classification=classification, action_family=action_family):
                route = next(
                    route
                    for route in baseline["routes"]
                    if route.get("classification") == classification
                    and route.get("action_family") == action_family
                )
                for field, expected in expected_bindings.items():
                    self.assertEqual(expected, route[field])
                self.assertIn(
                    "PERMISSION_DENIED",
                    route["canonical_errors"]["any_of"],
                )
                if classification == "security_lock_export_scoped":
                    self.assertIn(
                        "AUTH_SESSION_REVOKED",
                        route["canonical_errors"]["any_of"],
                    )

        for (classification, action_family), expected_bindings in expected_routes.items():
            for field, expected in expected_bindings.items():
                for mutation_name, mutation_key, mutate in (
                    ("missing", "source", lambda binding: binding.pop("source")),
                    (
                        "altered",
                        "comparison",
                        lambda binding: binding.__setitem__(
                            "comparison", "unexpected_comparison"
                        ),
                    ),
                    (
                        "altered mismatch",
                        "mismatch",
                        lambda binding: binding.__setitem__(
                            "mismatch", "unexpected_error"
                        ),
                    ),
                    (
                        "incomplete",
                        "required",
                        lambda binding: binding["required"].pop(),
                    ),
                ):
                    if mutation_key not in expected:
                        continue
                    with self.subTest(
                        classification=classification,
                        action_family=action_family,
                        field=field,
                        mutation=mutation_name,
                    ):
                        document = copy.deepcopy(baseline)
                        route = next(
                            route
                            for route in document["routes"]
                            if route.get("classification") == classification
                            and route.get("action_family") == action_family
                        )
                        mutate(route[field])
                        errors = validate_document(self.validator, document)
                        self.assertIn(
                            f"{self.validator.route_label(route)} {field} "
                            f"must declare exactly {expected}",
                            errors,
                        )

    def test_recovery_export_audit_contracts_are_exact(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_contracts = (
            (
                "security_lock_export_scoped",
                "security_lock_export",
                self.validator.SECURITY_LOCK_EXPORT_CONTENT_AUDIT_CONTRACT,
            ),
            (
                "pending_deletion_scoped",
                "pending_deletion_access",
                self.validator.PENDING_DELETION_EXPORT_CONTENT_AUDIT_CONTRACT,
            ),
        )
        for classification, auth_path, expected_contract in expected_contracts:
            for action_family in self.validator.RECOVERY_EXPORT_AUDITED_ACTION_FAMILIES:
                with self.subTest(
                    classification=classification,
                    action_family=action_family,
                ):
                    route = next(
                        route
                        for route in baseline["routes"]
                        if route.get("classification") == classification
                        and route.get("auth_path") == auth_path
                        and route.get("action_family") == action_family
                    )
                    self.assertEqual(expected_contract, route["audit_contract"])

                    for mutation_name, mutate in (
                        ("missing", lambda route: route.pop("audit_contract")),
                        (
                            "unexpected",
                            lambda route: route.__setitem__(
                                "audit_contract", "unexpected_audit_contract"
                            ),
                        ),
                    ):
                        with self.subTest(mutation=mutation_name):
                            document = copy.deepcopy(baseline)
                            mutated_route = next(
                                route
                                for route in document["routes"]
                                if route.get("classification") == classification
                                and route.get("auth_path") == auth_path
                                and route.get("action_family") == action_family
                            )
                            mutate(mutated_route)
                            errors = validate_document(self.validator, document)
                            self.assertIn(
                                f"routes[{route_index(document, mutated_route)}] "
                                f"{self.validator.route_label(mutated_route)} "
                                f"{action_family} must declare audit_contract "
                                f"{expected_contract}",
                                errors,
                            )

    def test_active_account_export_audit_contracts_are_exact(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_contract = self.validator.ACTIVE_ACCOUNT_EXPORT_CONTENT_AUDIT_CONTRACT
        for action_family in self.validator.RECOVERY_EXPORT_AUDITED_ACTION_FAMILIES:
            with self.subTest(action_family=action_family):
                route = export_route_for(baseline, action_family)
                self.assertEqual(expected_contract, route["audit_contract"])

                for mutation_name, mutate in (
                    ("missing", lambda route: route.pop("audit_contract")),
                    (
                        "unexpected",
                        lambda route: route.__setitem__(
                            "audit_contract", "unexpected_audit_contract"
                        ),
                    ),
                ):
                    with self.subTest(mutation=mutation_name):
                        document = copy.deepcopy(baseline)
                        mutated_route = export_route_for(document, action_family)
                        mutate(mutated_route)
                        errors = validate_document(self.validator, document)
                        expected_error = f"active account {action_family}"
                        self.assertIn(
                            f"routes[{route_index(document, mutated_route)}] "
                            f"{self.validator.route_label(mutated_route)} "
                            f"{expected_error} must declare audit_contract {expected_contract}",
                            errors,
                        )

    def test_export_initiation_requires_availability_for_every_account_state(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        export_routes = self.validator.matching_routes(
            baseline["routes"],
            "account-service",
            "POST /accounts/{accountId}/exports",
        )
        self.assertEqual(3, len(export_routes))
        for route in export_routes:
            self.assertEqual("export_initiate", route["action_family"])
            self.assertIn("export_availability", route["required_live_checks"])

        for route_position in range(len(export_routes)):
            with self.subTest(route_position=route_position):
                document = copy.deepcopy(baseline)
                mutated_routes = self.validator.matching_routes(
                    document["routes"],
                    "account-service",
                    "POST /accounts/{accountId}/exports",
                )
                mutated_route = mutated_routes[route_position]
                mutated_route["required_live_checks"].remove("export_availability")
                errors = validate_document(self.validator, document)
                label = self.validator.route_label(mutated_route)
                self.assertIn(
                    f"{label} export_initiate must require live check "
                    "export_availability",
                    errors,
                )

    def test_active_export_routes_require_authoritative_account_state_check(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route_specs = (
            ("POST /accounts/{accountId}/exports", "export_initiate"),
            ("GET /accounts/{accountId}/exports/{exportId}", "export_status"),
            (
                "GET /accounts/{accountId}/exports/{exportId}/content",
                "export_content",
            ),
        )
        for route_name, action_family in route_specs:
            with self.subTest(route=route_name):
                route = export_route_for(baseline, action_family)
                self.assertEqual(action_family, route["action_family"])
                self.assertIn(
                    "account_state_export_eligible", route["required_live_checks"]
                )
                self.assertIn(
                    "current_account_generation", route["required_live_checks"]
                )
                self.assertNotIn("account_generation", route["required_live_checks"])

                document = copy.deepcopy(baseline)
                mutated_route = export_route_for(document, action_family)
                mutated_route["required_live_checks"].remove(
                    "account_state_export_eligible"
                )
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"{self.validator.route_label(mutated_route)} {action_family} "
                    "must require live check account_state_export_eligible",
                    errors,
                )

    def test_export_content_requires_state_appropriate_live_checks(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        export_routes = self.validator.matching_routes(
            baseline["routes"],
            "account-service",
            "GET /accounts/{accountId}/exports/{exportId}/content",
        )
        required_checks = self.validator.EXPORT_CONTENT_REQUIRED_LIVE_CHECKS
        self.assertEqual(
            {"recent_account_authentication", "export_availability"},
            required_checks,
        )
        self.assertEqual(
            {
                "active",
                "security_locked",
                "deactivated_pending_delete",
            },
            {
                self.validator.applicability_value(
                    route, "account_state", "test export content state", []
                )
                for route in export_routes
            },
        )
        for route_position, route in enumerate(export_routes):
            account_state = self.validator.applicability_value(
                route, "account_state", "test export content state", []
            )
            state_required_checks = set(required_checks)
            if account_state != "active":
                state_required_checks.discard("recent_account_authentication")
            with self.subTest(
                account_state=account_state
            ):
                self.assertEqual("export_content", route["action_family"])
                self.assertTrue(
                    state_required_checks.issubset(set(route["required_live_checks"]))
                )
                if account_state != "active":
                    self.assertNotIn(
                        "recent_account_authentication", route["required_live_checks"]
                    )
                for required_check in sorted(state_required_checks):
                    document = copy.deepcopy(baseline)
                    mutated_route = self.validator.matching_routes(
                        document["routes"],
                        "account-service",
                        "GET /accounts/{accountId}/exports/{exportId}/content",
                    )[route_position]
                    mutated_route["required_live_checks"].remove(required_check)
                    errors = validate_document(self.validator, document)
                    label = self.validator.route_label(mutated_route)
                    with self.subTest(required_check=required_check):
                        self.assertIn(
                            f"{label} export_content must require live check "
                            f"{required_check}",
                            errors,
                        )

    def test_export_state_branches_are_exact_and_mutually_exclusive(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_branches = self.validator.ACCOUNT_EXPORT_BRANCHES
        for route_name in self.validator.ACCOUNT_EXPORT_ROUTE_ACTION_FAMILIES:
            with self.subTest(route=route_name):
                routes = self.validator.matching_routes(
                    baseline["routes"], route_name[0], route_name[1]
                )
                self.assertEqual(
                    expected_branches,
                    {
                        (
                            self.validator.applicability_value(
                                route,
                                "account_state",
                                "test export state branch",
                                [],
                            ),
                            route["classification"],
                        )
                        for route in routes
                    },
                )

        document = copy.deepcopy(baseline)
        active = next(
            route
            for route in self.validator.matching_routes(
                document["routes"],
                "account-service",
                "POST /accounts/{accountId}/exports",
            )
            if self.validator.applicability_value(
                route, "account_state", "test active export initiation", []
            )
            == "active"
        )
        active["applicability"]["account_state"] = "security_locked"
        errors = validate_document(self.validator, document)
        self.assertIn(
            f"{self.validator.route_label(active)} account_state='security_locked' "
            "must use classification security_lock_export_scoped",
            errors,
        )

    def test_account_export_applicability_is_closed_and_fail_closed(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        self.assertEqual(
            self.validator.ACCOUNT_STATE_VOCABULARY,
            baseline["account_state_vocabulary"],
        )
        applicability = baseline["account_export_applicability"]
        self.assertEqual("exhaustive", applicability["coverage"])
        self.assertEqual("forbidden", applicability["overlap"])
        self.assertEqual("deny", applicability["unmatched"])
        self.assertEqual(
            self.validator.ACCOUNT_EXPORT_APPLICABILITY_RULES,
            applicability["rules"],
        )

        reordered = copy.deepcopy(baseline)
        reordered["account_export_applicability"]["rules"] = list(
            reversed(reordered["account_export_applicability"]["rules"])
        )
        self.assertEqual([], validate_document(self.validator, reordered))

        for mutation_name, mutate, expected_error in (
            (
                "vocabulary",
                lambda document: document["account_state_vocabulary"].append(
                    "unknown"
                ),
                "account_state_vocabulary must declare exactly",
            ),
            (
                "coverage",
                lambda document: document["account_export_applicability"].__setitem__(
                    "coverage", "partial"
                ),
                "account_export_applicability.coverage must be 'exhaustive'",
            ),
            (
                "overlap",
                lambda document: document["account_export_applicability"].__setitem__(
                    "overlap", "allowed"
                ),
                "account_export_applicability.overlap must be 'forbidden'",
            ),
            (
                "unmatched",
                lambda document: document["account_export_applicability"].__setitem__(
                    "unmatched", "allow"
                ),
                "account_export_applicability.unmatched must be 'deny'",
            ),
            (
                "rules",
                lambda document: document["account_export_applicability"][
                    "rules"
                ].pop(),
                "account_export_applicability.rules must declare exactly",
            ),
        ):
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutate(document)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(expected_error in error for error in errors),
                    errors,
                )

        for mutation_name, mutate in (
            ("missing", lambda applicability: applicability.pop("rules")),
            ("non-list", lambda applicability: applicability.__setitem__("rules", {})),
            (
                "non-serializable",
                lambda applicability: applicability.__setitem__("rules", [object()]),
            ),
        ):
            with self.subTest(rules=mutation_name):
                document = copy.deepcopy(baseline)
                mutate(document["account_export_applicability"])
                errors = []
                self.validator.validate_account_export_applicability(document, errors)
                self.assertIn(
                    "account_export_applicability.rules must declare exactly the "
                    "canonical export initiation, status, and content account-state rules",
                    errors,
                )

        active_route = next(
            route
            for route in baseline["routes"]
            if self.validator.route_set_key(route)
            == self.validator.EXPORT_INITIATION_ROUTE_IDENTITY
            and route.get("classification") == "account_scoped"
        )

        document = copy.deepcopy(baseline)
        overlapping_route = copy.deepcopy(active_route)
        overlapping_route["applicability"]["all_of"] = [
            {"client_variant": "additional"}
        ]
        document["routes"].append(overlapping_route)
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "account-service POST /accounts/{accountId}/exports must declare "
                "exactly the mutually exclusive account export branches" in error
                for error in errors
            ),
            errors,
        )

        document = copy.deepcopy(baseline)
        unmatched_route = next(
            route
            for route in document["routes"]
            if self.validator.route_set_key(route)
            == self.validator.EXPORT_INITIATION_ROUTE_IDENTITY
            and route.get("classification") == "account_scoped"
        )
        unmatched_route["applicability"]["account_state"] = "unknown"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "must declare one of the canonical account export states" in error
                for error in errors
            ),
            errors,
        )

    def test_export_applicability_conflict_uses_one_route_label_diagnostic(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = next(
            route
            for route in document["routes"]
            if self.validator.route_set_key(route)
            == (
                "account-service",
                "GET /accounts/{accountId}/exports/{exportId}/content",
            )
            and route.get("classification") == "account_scoped"
        )
        route["applicability"]["all_of"] = [
            {"account_state": "security_locked"}
        ]
        errors = validate_document(self.validator, document)
        expected_error = (
            f"{self.validator.route_label(route)} has conflicting applicability "
            "values for account_state: ['active', 'security_locked']"
        )
        self.assertEqual(1, errors.count(expected_error))

    def test_active_account_export_routes_are_canonical_and_caller_only(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route_specs = (
            ("POST /accounts/{accountId}/exports", "export_initiate"),
            ("GET /accounts/{accountId}/exports/{exportId}", "export_status"),
            (
                "GET /accounts/{accountId}/exports/{exportId}/content",
                "export_content",
            ),
        )
        for route_name, action_family in route_specs:
            with self.subTest(route=route_name):
                active = export_route_for(baseline, action_family)
                self.assertEqual("target_not_currently_routable", active["route_status"])
                self.assertEqual(
                    "active",
                    self.validator.applicability_value(
                        active, "account_state", "test active export route", []
                    ),
                )
                self.assertEqual(action_family, active["action_family"])
                self.assertEqual("caller_account_id", active["subject_binding"])
                self.assertEqual("forbidden", active["platform_admin_override"])
                self.assertEqual(
                    self.validator.ACTIVE_ACCOUNT_EXPORT_OPERATION_BINDINGS[
                        action_family
                    ],
                    active["export_operation_binding"],
                )
                if action_family == "export_initiate":
                    self.assertTrue(
                        self.validator.EXPORT_INITIATION_REQUIRED_CANONICAL_ERRORS
                        .issubset(set(active["canonical_errors"]["any_of"]))
                    )
                self.assertNotIn("account_authorization_branches", active)
                self.assertIn(
                    "account_state_export_eligible", active["required_live_checks"]
                )

        document = copy.deepcopy(baseline)
        active_initiation = export_route_for(document, "export_initiate")
        active_initiation.pop("export_operation_binding")
        errors = validate_document(self.validator, document)
        self.assertIn(
            f"{self.validator.route_label(active_initiation)} "
            "export_operation_binding must declare exactly "
            f"{self.validator.ACTIVE_ACCOUNT_EXPORT_OPERATION_BINDINGS['export_initiate']}",
            errors,
        )

        document = copy.deepcopy(baseline)
        active_initiation = export_route_for(document, "export_initiate")
        active_initiation["canonical_errors"]["any_of"].remove("PERMISSION_DENIED")
        errors = validate_document(self.validator, document)
        self.assertIn(
            f"{self.validator.route_label(active_initiation)} export_initiate must "
            "declare PERMISSION_DENIED",
            errors,
        )

        for route_name, action_family in route_specs:
            active_export_name = action_family.removeprefix("export_")
            for mutation_name, mutate, expected_suffix in (
                (
                    "platform admin override",
                    lambda route: route.__setitem__(
                        "platform_admin_override", "platformAdmin_only"
                    ),
                    (
                        f"active export {active_export_name} must declare "
                        "platform_admin_override forbidden"
                    ),
                ),
                (
                    "non-caller subject binding",
                    lambda route: route.__setitem__(
                        "subject_binding", "explicit_target_account_id"
                    ),
                    (
                        f"active export {active_export_name} must bind to "
                        "caller_account_id"
                    ),
                ),
                (
                    "account authorization branches",
                    lambda route: route.__setitem__(
                        "account_authorization_branches", []
                    ),
                    (
                        f"active export {active_export_name} must not declare "
                        "account_authorization_branches"
                    ),
                ),
                (
                    "non-active applicability",
                    lambda route: route["applicability"].__setitem__(
                        "account_state", "security_locked"
                    ),
                    (
                        "must declare applicability account_state='active'"
                        if route_name == "POST /accounts/{accountId}/exports"
                        else "account_state='security_locked' must use classification "
                        "security_lock_export_scoped"
                    ),
                ),
            ):
                with self.subTest(route=route_name, mutation=mutation_name):
                    document = copy.deepcopy(baseline)
                    mutated_route = export_route_for(document, action_family)
                    mutate(mutated_route)
                    errors = validate_document(self.validator, document)
                    expected_label = self.validator.route_label(mutated_route)
                    self.assertIn(
                        f"{expected_label} {expected_suffix}",
                        errors,
                    )

    def test_legacy_export_account_route_points_to_canonical_target(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        legacy = route_for(baseline, "account-service", "ExportAccount")
        self.assertEqual("current_openapi_operator_surface", legacy["route_status"])
        self.assertEqual(
            "POST /accounts/{accountId}/exports", legacy["canonical_target_route"]
        )
        self.assertNotIn("canonical_target", legacy)
        self.assertIsInstance(
            route_for(baseline, "game-session-service", "PLAY")["canonical_target"],
            dict,
        )
        self.assertIsInstance(
            route_for(baseline, "account-service", "IssueConnectToken")[
                "canonical_target"
            ],
            dict,
        )
        self.assertTrue(
            any(
                "legacy platformAdmin override" in drift
                for drift in legacy["implementation_status"]["known_drift"]
            )
        )
        self.assertEqual([], validate_document(self.validator, baseline))

        for field, value, expected_error in (
            (
                "route_status",
                "target_not_currently_routable",
                (
                    "account-service ExportAccount legacy export route must declare "
                    "route_status current_openapi_operator_surface"
                ),
            ),
            (
                "canonical_target_route",
                "ExportAccount",
                (
                    "account-service ExportAccount legacy export route must point to "
                    "canonical target POST /accounts/{accountId}/exports"
                ),
            ),
        ):
            with self.subTest(legacy_field=field):
                document = copy.deepcopy(baseline)
                route_for(document, "account-service", "ExportAccount")[field] = value
                errors = validate_document(self.validator, document)
                self.assertIn(expected_error, errors)

    def test_export_initiation_identity_and_action_family_cannot_bypass_availability(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "padded service",
                lambda route: route.__setitem__("service", " account-service "),
                False,
            ),
            (
                "padded route",
                lambda route: route.__setitem__(
                    "route", " POST /accounts/{accountId}/exports "
                ),
                False,
            ),
            (
                "missing action family",
                lambda route: route.pop("action_family"),
                True,
            ),
            (
                "alternate action family",
                lambda route: route.__setitem__("action_family", "export_status"),
                True,
            ),
        )
        for mutation_name, mutate, expects_action_family_error in mutations:
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                route = self.validator.matching_routes(
                    document["routes"],
                    "account-service",
                    "POST /accounts/{accountId}/exports",
                )[0]
                mutate(route)
                route["required_live_checks"].remove("export_availability")
                errors = validate_document(self.validator, document)
                label = self.validator.route_label(route)
                self.assertIn(
                    f"{label} export_initiate must require live check "
                    "export_availability",
                    errors,
                )
                if expects_action_family_error:
                    self.assertIn(
                        f"{label} must declare action_family export_initiate",
                        errors,
                    )

    def test_export_initiation_requires_normalized_identity(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for route in document["routes"]:
            if self.validator.route_set_key(route) == (
                "account-service",
                "POST /accounts/{accountId}/exports",
            ):
                route["service"] = "other-service"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "matrix must contain normalized export-initiation route identity"
                in error
                for error in errors
            )
        )

    def test_capacity_admission_declares_distinct_absent_and_present_zero_vectors(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            baseline, "account-service", "CommitTenantCapacityAdmission"
        )
        self.assertEqual(
            self.validator.CAPACITY_DELTA_WIRE_CONTRACT,
            route["capacity_delta_wire_contract"],
        )
        self.assertEqual(
            "rejected",
            route["capacity_delta_wire_contract"]["boolean_zero_encoding"],
        )
        self.assertEqual(
            "int64_varint",
            route["capacity_delta_wire_contract"]["golden_vectors"]["present_zero"][
                "protobuf_wire_value_type"
            ],
        )
        self.assertEqual(
            "decimal_string",
            route["capacity_delta_wire_contract"]["golden_vectors"]["present_zero"][
                "canonical_json_wire_value_type"
            ],
        )
        self.assertEqual(
            "0",
            route["capacity_delta_wire_contract"]["golden_vectors"]["present_zero"][
                "canonical_json_wire_value"
            ],
        )
        self.assertEqual(
            "accepted_pending_owner_execution",
            route["capacity_delta_wire_contract"]["golden_vectors"]["present_zero"][
                "expected_outcome"
            ],
        )
        self.assertEqual(
            {
                "delta": "exactly_zero",
                "shape_proof": "exact_prior_shape_or_account_validated_non_expanding_shape",
                "standalone_zero_proof": "forbidden",
                "account_commitment": "required_after_shape_validation",
                "attempt_fence": "same_as_capacity_creation",
                "replay": "same_as_capacity_creation",
                "reconciliation": "same_as_capacity_creation",
                "owner_execution": "same_as_capacity_creation",
                "accepted_outcome_after_account_validation": "accepted_pending_owner_execution",
                "usage_effect": "no_usage_mutation",
            },
            route["capacity_delta_wire_contract"]["operation_modes"][
                "non_expanding_recovery"
            ],
        )
        self.assertEqual(
            self.validator.CAPACITY_ADMISSION_REQUIRED_FIELDS,
            route["required_fields"],
        )
        self.assertEqual([], validate_document(self.validator, baseline))

        for field in self.validator.CAPACITY_ADMISSION_REQUIRED_FIELDS:
            with self.subTest(mutation=f"missing {field}"):
                missing_field = copy.deepcopy(baseline)
                route_for(
                    missing_field, "account-service", "CommitTenantCapacityAdmission"
                )["required_fields"].remove(field)
                self.assertTrue(
                    any(
                        "must require capacity_delta with explicit presence" in error
                        for error in validate_document(self.validator, missing_field)
                    )
                )

        extra_field = copy.deepcopy(baseline)
        route_for(
            extra_field, "account-service", "CommitTenantCapacityAdmission"
        )["required_fields"].append("unexpected_field")
        self.assertTrue(
            any(
                "must require capacity_delta with explicit presence" in error
                for error in validate_document(self.validator, extra_field)
            )
        )

        expected_error = (
            f"{self.validator.route_label(route)} must declare explicit "
            "capacityDelta wire presence with distinct absent and present_zero "
            "golden vectors"
        )
        missing_contract = copy.deepcopy(baseline)
        route_for(
            missing_contract, "account-service", "CommitTenantCapacityAdmission"
        ).pop("capacity_delta_wire_contract")
        self.assertIn(
            expected_error, validate_document(self.validator, missing_contract)
        )

        for mutation_name, mutate in (
            (
                "missing absent vector",
                lambda contract: contract["golden_vectors"].pop("absent"),
            ),
            (
                "present zero vector encoded as absent",
                lambda contract: contract["golden_vectors"]["present_zero"].__setitem__(
                    "presence", "absent"
                ),
            ),
            (
                "absent vector encoded as zero",
                lambda contract: contract["golden_vectors"]["absent"].__setitem__(
                    "protobuf_wire_value", 0
                ),
            ),
            (
                "present zero vector encoded as boolean",
                lambda contract: contract["golden_vectors"]["present_zero"].__setitem__(
                    "protobuf_wire_value", False
                ),
            ),
            (
                "boolean zero accepted by contract",
                lambda contract: contract.__setitem__(
                    "boolean_zero_encoding", "explicit_zero"
                ),
            ),
            (
                "present zero vector missing protobuf type",
                lambda contract: contract["golden_vectors"]["present_zero"].pop(
                    "protobuf_wire_value_type"
                ),
            ),
            (
                "present zero vector missing expected outcome",
                lambda contract: contract["golden_vectors"]["present_zero"].pop(
                    "expected_outcome"
                ),
            ),
            (
                "present zero vector encoded as non-integer",
                lambda contract: contract["golden_vectors"]["present_zero"].__setitem__(
                    "protobuf_wire_value", 0.0
                ),
            ),
            (
                "present zero vector missing canonical JSON type",
                lambda contract: contract["golden_vectors"]["present_zero"].pop(
                    "canonical_json_wire_value_type"
                ),
            ),
            (
                "present zero vector encoded as JSON integer",
                lambda contract: contract["golden_vectors"]["present_zero"].__setitem__(
                    "canonical_json_wire_value", 0
                ),
            ),
            (
                "present zero permits standalone proof",
                lambda contract: contract["operation_modes"][
                    "non_expanding_recovery"
                ].__setitem__("standalone_zero_proof", "accepted"),
            ),
            (
                "present zero omits Account shape validation",
                lambda contract: contract["operation_modes"][
                    "non_expanding_recovery"
                ].__setitem__("shape_proof", "capacity_delta_only"),
            ),
            (
                "present zero mutates usage",
                lambda contract: contract["operation_modes"][
                    "non_expanding_recovery"
                ].__setitem__("usage_effect", "reserve_or_increment"),
            ),
        ):
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutate(mutated_route["capacity_delta_wire_contract"])
                errors = validate_document(self.validator, document)
                self.assertIn(expected_error, errors)

    def test_capacity_admission_requires_attempt_fence_and_rejection_contract(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            baseline, "account-service", "CommitTenantCapacityAdmission"
        )
        self.assertEqual(
            self.validator.CAPACITY_ATTEMPT_FENCE_CONTRACT,
            route["attempt_fence_contract"],
        )
        self.assertTrue(
            self.validator.REQUIRED_CAPACITY_ADMISSION_ERRORS.issubset(
                set(route["canonical_errors"]["any_of"])
            )
        )
        self.assertEqual(
            "no_accept_no_runtime_mutation_proof",
            route["canonical_errors"]["fence_rejection_requirements"],
        )
        self.assertEqual([], validate_document(self.validator, baseline))

        expected_attempt_error = (
            f"{self.validator.route_label(route)} must declare the canonical "
            "attempt_fence_contract"
        )
        for mutation_name, mutate in (
            (
                "missing capacity admission fence",
                lambda contract: contract.pop("capacity_admission_fence"),
            ),
            (
                "changed rearm effect",
                lambda contract: contract.__setitem__(
                    "rearm_effect", "advances_fence_only"
                ),
            ),
            (
                "missing changed attempt ordering",
                lambda contract: contract.pop("changed_attempt_without_rearm_ordering"),
            ),
        ):
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutate(mutated_route["attempt_fence_contract"])
                self.assertIn(
                    expected_attempt_error, validate_document(self.validator, document)
                )

        expected_fence_error = (
            f"{self.validator.route_label(route)} canonical_errors.any_of must "
            "retain FENCE_REJECTED"
        )
        missing_fence_error = copy.deepcopy(baseline)
        route_for(
            missing_fence_error, "account-service", "CommitTenantCapacityAdmission"
        )["canonical_errors"]["any_of"].remove("FENCE_REJECTED")
        self.assertIn(expected_fence_error, validate_document(self.validator, missing_fence_error))

        missing_existing_error = copy.deepcopy(baseline)
        route_for(
            missing_existing_error,
            "account-service",
            "CommitTenantCapacityAdmission",
        )["canonical_errors"]["any_of"].remove("CAPACITY_QUOTA_EXCEEDED")
        self.assertIn(
            "canonical_errors.any_of must retain CAPACITY_QUOTA_EXCEEDED",
            "\n".join(validate_document(self.validator, missing_existing_error)),
        )

        expected_proof_error = (
            f"{self.validator.route_label(route)} canonical_errors must require "
            "no_accept_no_runtime_mutation_proof for FENCE_REJECTED"
        )
        for mutation_name, mutate in (
            (
                "missing fence proof metadata",
                lambda canonical_errors: canonical_errors.pop(
                    "fence_rejection_requirements"
                ),
            ),
            (
                "wrong fence proof metadata",
                lambda canonical_errors: canonical_errors.__setitem__(
                    "fence_rejection_requirements", "no_commit_proof"
                ),
            ),
        ):
            with self.subTest(mutation=mutation_name):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutate(mutated_route["canonical_errors"])
                self.assertIn(
                    expected_proof_error, validate_document(self.validator, document)
                )

    def test_capacity_admission_routable_game_session_requires_all_player_binding_checks(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_checks = (
            self.validator.REQUIRED_CAPACITY_GAME_SESSION_PLAYER_BINDING_CHECKS
        )
        route = route_for(
            baseline, "account-service", "CommitTenantCapacityAdmission"
        )
        game_session_policy = next(
            policy
            for policy in route["caller_policies"]
            if policy["caller"] == "game-session-service"
        )
        self.assertTrue(
            expected_checks.issubset(set(game_session_policy["required_live_checks"]))
        )
        for missing_check in sorted(expected_checks):
            with self.subTest(missing_check=missing_check):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutated_route["route_status"] = "current_openapi_operator_surface"
                mutated_policy = next(
                    policy
                    for policy in mutated_route["caller_policies"]
                    if policy["caller"] == "game-session-service"
                )
                mutated_policy["required_live_checks"].remove(missing_check)
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "account-service CommitTenantCapacityAdmission game-session caller "
                    "policy must require the complete player-binding live-check set: "
                    f"missing ['{missing_check}']",
                    errors,
                )

    def test_capacity_admission_requires_exactly_one_game_session_caller_policy(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            baseline, "account-service", "CommitTenantCapacityAdmission"
        )
        game_session_policy = next(
            policy
            for policy in route["caller_policies"]
            if policy["caller"] == "game-session-service"
        )

        for policy_count in (0, 2):
            with self.subTest(policy_count=policy_count):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutated_route["caller_policies"] = (
                    []
                    if policy_count == 0
                    else [game_session_policy, copy.deepcopy(game_session_policy)]
                )

                errors = validate_document(self.validator, document)

                self.assertIn(
                    "account-service CommitTenantCapacityAdmission must contain exactly "
                    "one game-session-service caller policy",
                    errors,
                )

    def test_capacity_admission_routable_world_management_requires_all_caller_checks(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_checks = self.validator.REQUIRED_CAPACITY_WORLD_MANAGEMENT_CALLER_CHECKS
        route = route_for(
            baseline, "account-service", "CommitTenantCapacityAdmission"
        )
        world_management_policy = next(
            policy
            for policy in route["caller_policies"]
            if policy["caller"] == "world-management-service"
        )
        self.assertEqual(
            expected_checks,
            expected_checks.intersection(
                set(world_management_policy["required_live_checks"])
            ),
        )
        for missing_check in sorted(expected_checks):
            with self.subTest(missing_check=missing_check):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutated_policy = next(
                    policy
                    for policy in mutated_route["caller_policies"]
                    if policy["caller"] == "world-management-service"
                )
                mutated_policy["required_live_checks"].remove(missing_check)
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "account-service CommitTenantCapacityAdmission "
                    "world-management caller policy must require the complete "
                    "capacity-admission live-check set: "
                    f"missing ['{missing_check}']",
                    errors,
                )

    def test_capacity_admission_requires_exactly_one_world_management_caller_policy(
        self,
    ):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            baseline, "account-service", "CommitTenantCapacityAdmission"
        )
        world_management_policy = next(
            policy
            for policy in route["caller_policies"]
            if policy["caller"] == "world-management-service"
        )

        for policy_count in (0, 2):
            with self.subTest(policy_count=policy_count):
                document = copy.deepcopy(baseline)
                mutated_route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                mutated_route["caller_policies"] = (
                    [
                        policy
                        for policy in mutated_route["caller_policies"]
                        if policy["caller"] != "world-management-service"
                    ]
                    if policy_count == 0
                    else mutated_route["caller_policies"]
                    + [copy.deepcopy(world_management_policy)]
                )
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "account-service CommitTenantCapacityAdmission must contain exactly "
                    "one world-management-service caller policy",
                    errors,
                )

    def test_capacity_admission_rejects_extra_caller_policy_alternative(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "CommitTenantCapacityAdmission"
        )
        route["caller_policies"].append(copy.deepcopy(route["caller_policies"][0]))
        route["caller_policies"][-1]["caller"] = "unexpected-service"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "account-service CommitTenantCapacityAdmission must contain exactly "
                "the canonical caller-policy alternatives" in error
                for error in errors
            )
        )

    def test_capacity_admission_rejects_wrong_identity_or_auth_path(self):
        mutations = (
            ("mtls_identity", "spiffe://firemud/ns/{namespace}/sa/other-service"),
            ("auth_path", "exact_mtls_workload"),
        )
        for field, value in mutations:
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                policy = next(
                    policy
                    for policy in route["caller_policies"]
                    if policy["caller"] == "game-session-service"
                )
                policy[field] = value
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "must exactly match the canonical caller" in error
                        for error in errors
                    )
                )

    def test_capacity_admission_rejects_altered_security_fields(self):
        mutations = (
            ("issued_token_state", "current_exact_active_registry_record"),
            ("delegated_subject", "instance_lifecycle_context"),
            ("tenant_billing_authority_generation_applies", False),
            ("realm_grant_version", "optional"),
        )
        for field, value in mutations:
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(
                    document, "account-service", "CommitTenantCapacityAdmission"
                )
                policy = next(
                    policy
                    for policy in route["caller_policies"]
                    if policy["caller"] == "game-session-service"
                )
                policy[field] = value
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "must exactly match the canonical caller" in error
                        for error in errors
                    )
                )

    def test_registry_backed_jwt_routes_require_closed_issued_token_state(self):
        mutations = (
            ("missing", None),
            ("invalid", "not-a-token-state"),
        )
        for mutation, value in mutations:
            with self.subTest(mutation=mutation):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(
                    document, "account-service", "GET /auth/bootstrap/worlds"
                )
                if mutation == "missing":
                    route.pop("issued_token_state")
                else:
                    route["issued_token_state"] = value
                errors = validate_document(self.validator, document)
                route_index = document["routes"].index(route)
                expected_error = (
                    f"matrix.routes[{route_index}] must declare issued_token_state "
                    "for accepted token profiles"
                    if mutation == "missing"
                    else f"matrix.routes[{route_index}] issued_token_state must be "
                    "one of the closed vocabulary: "
                    f"{sorted(self.validator.ISSUED_TOKEN_STATE_VOCABULARY)}"
                )
                self.assertIn(expected_error, errors)

    def test_unmapped_mixed_token_profiles_require_issued_token_state_mapping(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "AuthLogout")
        route["accepted_token_profiles"] = [
            "control-ui",
            "player-bootstrap",
            "gameplay-connect",
        ]
        route["accepted_token_profile_audiences"]["gameplay-connect"] = (
            "gameplay-connect"
        )
        route["accepted_token_profile_types"]["gameplay-connect"] = (
            "gameplay_handshake"
        )
        route["accepted_token_profile_issuers"]["gameplay-connect"] = (
            "firemud-account-service"
        )
        route.pop("issued_token_state")

        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "have no explicit issued_token_state mapping" in error
                for error in errors
            )
        )

    def test_player_bootstrap_conditional_branches_require_issued_token_state(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document,
            "account-service",
            "GET /auth/bootstrap/worlds/{worldSlug}/realms",
        )
        route["conditional_branches"]["private_or_playtest"].pop(
            "issued_token_state"
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any("conditional_branches['private_or_playtest']" in error for error in errors)
        )

    def test_conditional_branch_token_state_vocabulary_checked_without_profiles(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "REALMS")
        route["conditional_branches"]["public_production"][
            "issued_token_state"
        ] = "not-a-token-state"

        errors = validate_document(self.validator, document)

        self.assertTrue(
            any(
                "conditional_branches['public_production'] issued_token_state must be "
                "one of the closed vocabulary" in error
                for error in errors
            )
        )

    def test_reporting_billing_route_has_no_mutation_provider_contract(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "BillingArtifactsTenant")
        self.assertEqual("billing_reporting", route["response_profile"])
        self.assertNotIn("mutation_contract", route)
        self.assertNotIn("provider_instrument_contract", route)

        for field in ("mutation_contract", "provider_instrument_contract"):
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", "BillingArtifactsTenant")
                route[field] = f"unexpected_{field}"
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"{self.validator.route_label(route)} billing_reporting route must not "
                    f"declare {field}",
                    errors,
                )

    def test_no_target_tenant_classifications_are_closed_and_explicit(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        policy = document["tenant_generation_policy"]
        classifications = policy["no_target_tenant_classifications"]
        self.assertEqual(
            set(self.validator.REQUIRED_NO_TARGET_TENANT_CLASSIFICATIONS),
            set(classifications),
        )
        for classification, expected in self.validator.REQUIRED_NO_TARGET_TENANT_CLASSIFICATIONS.items():
            with self.subTest(classification=classification):
                entry = classifications[classification]
                self.assertFalse(entry["target_tenant_generation"])
                self.assertEqual(
                    expected["generation_behavior"], entry["generation_behavior"]
                )
                self.assertTrue(entry["contract_justification"])
                self.assertEqual(
                    expected["target_tenant_generation_advance_behavior"],
                    entry["target_tenant_generation_advance_behavior"],
                )

    def test_class_required_authority_is_metadata_not_universal_route_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        classifications = document["tenant_generation_policy"][
            "no_target_tenant_classifications"
        ]
        for classification, expected in self.validator.REQUIRED_NO_TARGET_TENANT_CLASSIFICATIONS.items():
            self.assertEqual(
                expected["required_authority"],
                set(classifications[classification]["required_authority"]),
            )
        join = route_for(document, "game-session-service", "JOIN")
        self.assertNotIn("membership", join["required_live_checks"])
        self.assertNotIn("membership_generation", join["required_live_checks"])
        account_route = route_for(document, "account-service", "ExportAccount")
        self.assertNotEqual(
            set(account_route["required_live_checks"]),
            set(classifications["account_scoped"]["required_authority"]),
        )
        pending_route = route_for(document, "account-service", "GET /accounts/{accountId}/deletion")
        self.assertEqual(
            set(pending_route["required_live_checks"]),
            set(classifications["pending_deletion_scoped"]["required_authority"])
            | {"pending_deletion_action_family"},
        )
        errors = validate_document(self.validator, document)
        self.assertEqual([], errors)

        document["tenant_generation_policy"]["no_target_tenant_classifications"][
            "public"
        ]["required_authority"].append("membership")
        errors = validate_document(self.validator, document)
        self.assertIn(
            "tenant_generation_policy.no_target_tenant_classifications.public "
            "has the wrong required authority metadata",
            errors,
        )

    def test_target_generation_denial_proof_is_scoped_to_tenant_authority(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        proof = document["tenant_generation_policy"]["negative_proof"]
        self.assertEqual(
            self.validator.REQUIRED_TENANT_AUTHORITY_CLASSIFICATIONS,
            set(proof["tenant_authority_classifications"]),
        )
        self.assertIn(
            "non_allowlisted_route_denied_after_target_tenant_generation_advance",
            proof["required"],
        )

        proof["tenant_authority_classifications"].append("account_scoped")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "tenant_authority_classifications must be exactly" in error
                for error in errors
            )
        )

    def test_no_target_routes_do_not_require_target_generation_fence(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route_keys = (
            ("account-service", "AuthLogout"),
            ("account-service", "DELETE /tenants/{tenantId}/memberships/me"),
        )
        for service, route_name in route_keys:
            with self.subTest(route=route_name):
                route = route_for(document, service, route_name)
                self.assertNotIn(
                    "target_tenant_generation", route.get("required_live_checks", [])
                )
                self.assertEqual(
                    "remains_valid",
                    document["tenant_generation_policy"][
                        "no_target_tenant_classifications"
                    ][route["classification"]][
                        "target_tenant_generation_advance_behavior"
                    ],
                )

        issue_connect_token = route_for(
            document, "account-service", "IssueConnectToken"
        )
        self.assertIn(
            "tenant_authority_generation", issue_connect_token["required_live_checks"]
        )
        self.assertNotIn(
            "target_tenant_generation", issue_connect_token["required_live_checks"]
        )
        self.assertIn(
            ("account-service", "IssueConnectToken"),
            self.validator.ROUTES_WITH_EXPLICIT_SELECTED_TENANT_AUTHORITY,
        )
        player_bootstrap_policy = document["tenant_generation_policy"][
            "no_target_tenant_classifications"
        ]["player_bootstrap_tenant"]
        self.assertEqual(
            "route_declared",
            player_bootstrap_policy["target_tenant_generation_advance_behavior"],
        )

        report_route = route_for(
            document, "logging-admin-service", "POST /reports"
        )
        report_route["required_live_checks"].append("target_tenant_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "logging-admin-service POST /reports must not require "
                "tenant-generation checks for no-target classification "
                "player_bootstrap_tenant" in error
                for error in errors
            )
        )

    def test_selected_tenant_generation_exception_matches_route_classification(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "IssueConnectToken")

        route["classification"] = "gameplay_admission"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "explicit selected-tenant authority must use classification "
                "player_bootstrap_tenant" in error
                for error in errors
            )
        )

        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "IssueConnectToken")
        route["tenant_authority_generation_applies"] = False
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "explicit selected-tenant authority must set "
                "tenant_authority_generation_applies=true" in error
                for error in errors
            )
        )

    def test_cross_tenant_safe_route_rejects_target_generation_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = next(
            route
            for route in document["routes"]
            if route.get("classification") == "cross_tenant_support_safe"
        )
        route["required_live_checks"].append("target_tenant_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "must not require target membership or tenant generation checks"
                in error
                and "target_tenant_generation" in error
                for error in errors
            )
        )

    def test_multi_profile_route_requires_shared_type_and_issuer(self):
        for field in ("token_type", "token_issuer"):
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = configure_multi_profile_route(document)
                route[field] = "mismatch"
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "multi-profile token predicates must match the shared token_type/token_issuer"
                        in error
                        for error in errors
                    )
                )

    def test_multi_profile_route_requires_token_type_and_issuer(self):
        for field in ("token_type", "token_issuer"):
            with self.subTest(field=field):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = configure_multi_profile_route(document)
                route.pop(field)
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        "multi-profile routes must declare token_type/token_issuer"
                        in error
                        for error in errors
                    )
                )

    def test_multi_profile_route_rejects_scalar_audience(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = configure_multi_profile_route(document)
        route["token_audience"] = "control-ui"
        route.pop("token_type")
        route.pop("token_issuer")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any("must not declare scalar token_audience" in error for error in errors)
        )

    def test_differing_multi_profile_predicates_require_exact_maps(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "AuthLogout")
        route.pop("accepted_token_profile_types")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "differing multi-profile predicates require accepted_token_profile_types"
                in error
                for error in errors
            )
        )

    def test_caller_policy_shape_errors_are_not_duplicated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetTenantEntitlementsForRuntime"
        )
        policy = next(
            policy
            for policy in route["caller_policies"]
            if policy.get("caller") == "game-session-service"
        )
        policy.pop("accepted_token_profiles")
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            errors.count(
                "account-service GetTenantEntitlementsForRuntime caller_policies[0] accepted_token_profiles must be a list of strings"
            ),
        )
        self.assertFalse(
            any(
                "GetTenantEntitlementsForRuntime caller_policies[0] must declare token_type/token_issuer/token_audience as none"
                in error
                for error in errors
            )
        )

    def test_entitlement_route_cardinality_error_is_shared_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if not (
                route.get("service") == "account-service"
                and route.get("route") == "GetTenantEntitlementsForRuntime"
            )
        ]
        errors = []
        cardinality_errors = set()
        self.validator.validate_entitlement_contract(
            document, routes, errors, cardinality_errors
        )
        self.validator.validate_delegated_entitlements(
            routes, errors, cardinality_errors=cardinality_errors
        )
        self.assertEqual(
            [
                "matrix must contain exactly one account-service GetTenantEntitlementsForRuntime route"
            ],
            errors,
        )

    def test_profile_route_zero_match_cardinality_error_is_shared_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if self.validator.route_set_key(route) not in self.validator.PROFILE_ROUTES
        ]
        errors = []
        cardinality_errors = set()
        self.validator.validate_profile_authority_routes(
            routes, errors, cardinality_errors=cardinality_errors
        )
        self.validator.validate_profile_authority_routes(
            routes, errors, cardinality_errors=cardinality_errors
        )
        self.assertEqual(
            [
                "matrix must contain exactly one account-service GET /tenants/{tenantId}/profiles/{accountId} route",
                "matrix must contain exactly one account-service PUT /tenants/{tenantId}/profiles/{accountId} route",
            ],
            errors,
        )

    def test_missing_join_route_error_is_shared_once(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if not (
                route.get("service") == "game-session-service"
                and route.get("route") == "JOIN"
            )
        ]
        errors = []
        cardinality_errors = set()
        self.validator.validate_join_routes(
            routes, errors, cardinality_errors=cardinality_errors
        )
        self.validator.validate_join_routes(
            routes, errors, cardinality_errors=cardinality_errors
        )
        self.assertEqual(
            ["matrix must contain exactly one game-session-service JOIN route"],
            [
                error
                for error in errors
                if "exactly one game-session-service JOIN" in error
            ],
        )

    def test_privileged_control_cardinality_error_uses_shared_set(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        routes = [
            route
            for route in document["routes"]
            if not (
                route.get("service") == "account-service"
                and route.get("route") == "EnterPrivilegedControlWindow"
            )
        ]
        errors = []
        cardinality_errors = set()
        self.validator.validate_elevation_bootstrap(
            document, routes, errors, cardinality_errors
        )
        self.validator.validate_elevation_bootstrap(
            document, routes, errors, cardinality_errors
        )
        self.assertEqual(
            [
                (
                    "matrix must contain exactly one account-service "
                    "EnterPrivilegedControlWindow route"
                )
            ],
            errors,
        )

    def test_caller_policy_method_policy_error_is_not_duplicated(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetTenantEntitlementsForRuntime"
        )
        policy = next(
            policy
            for policy in route["caller_policies"]
            if policy.get("caller") == "game-session-service"
        )
        policy["method_policy"] = "all_methods"
        errors = validate_document(self.validator, document)
        self.assertEqual(
            1,
            errors.count(
                "account-service GetTenantEntitlementsForRuntime caller_policies[0] must declare method_policy exact_declared_route"
            ),
        )

    def test_known_drift_must_be_a_non_empty_list_of_strings(self):
        for malformed in ("scalar_drift", [], ["valid_drift", 7]):
            with self.subTest(malformed=malformed):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "account-service", "IssueConnectToken")
                route["implementation_status"]["known_drift"] = malformed
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        error.endswith(
                            "implementation_status.known_drift must be a non-empty list of strings"
                        )
                        for error in errors
                    )
                )

    def test_route_live_checks_must_be_a_list(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "WORLDS_PUBLIC")
        route["required_live_checks"] = "public_production_visibility"
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                error.startswith("matrix.routes[")
                and error.endswith("required_live_checks must be a list of strings")
                for error in errors
            )
        )

    def test_route_live_check_entries_must_be_strings(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "WORLDS_PUBLIC")
        route["required_live_checks"] = ["public_production_visibility", 7]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                error.startswith("matrix.routes[")
                and error.endswith("required_live_checks must be a list of strings")
                for error in errors
            )
        )

    def test_malformed_route_live_checks_are_reported_once_across_validators(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "POST /sessions")
        route["required_live_checks"] = "not-a-list"
        errors = validate_document(self.validator, document)
        structural_errors = [
            error
            for error in errors
            if error.endswith("required_live_checks must be a list of strings")
        ]
        self.assertEqual(1, len(structural_errors))
        self.assertTrue(
            any(
                "operator route must require live check current_operator_authorization"
                in error
                for error in errors
            )
        )

    def test_ws_game_live_checks_are_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = websocket_route(document, "first_party_web")
        route["required_live_checks"].remove("replay_admission_fence_match")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "/ws/game/** is missing required live checks" in error
                for error in errors
            )
        )

    def test_ws_game_policy_pressure_outcome_is_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = websocket_route(document, "first_party_web")
        route["handshake_error_classes"]["any_of"].remove("POLICY_PRESSURE")
        errors = validate_document(self.validator, document)
        self.assertTrue(any("POLICY_PRESSURE" in error for error in errors))

    def test_trusted_tcp_proxy_route_is_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = websocket_route(document, "trusted_tcp_proxy")
        route["applicability"]["all_of"][0]["connection_mode"] = (
            "missing_trusted_proxy"
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(any("trusted_tcp_proxy" in error for error in errors))

    def test_conflicting_ws_game_connection_modes_are_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = websocket_route(document, "trusted_tcp_proxy")
        route["applicability"]["all_of"].append(
            {"connection_mode": "first_party_web"}
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                f"{self.validator.route_label(route)} has conflicting applicability "
                "values for connection_mode" in error
                for error in errors
            )
        )

    def test_applicability_value_requires_direct_and_all_of_values_to_agree(self):
        route = {
            "applicability": {
                "connection_mode": "trusted_tcp_proxy",
                "all_of": [{"connection_mode": "trusted_tcp_proxy"}],
            }
        }
        errors = []
        self.assertEqual(
            "trusted_tcp_proxy",
            self.validator.applicability_value(
                route, "connection_mode", "/ws/game/**", errors
            ),
        )
        self.assertEqual([], errors)

    def test_applicability_value_preserves_missing_value_behavior(self):
        route = {"applicability": {"all_of": [{"other_key": "value"}]}}
        errors = []
        self.assertIsNone(
            self.validator.applicability_value(
                route, "connection_mode", "/ws/game/**", errors
            )
        )
        self.assertEqual([], errors)

    def test_applicability_value_rejects_direct_and_all_of_conflicts(self):
        route = {
            "applicability": {
                "connection_mode": "trusted_tcp_proxy",
                "all_of": [{"connection_mode": "first_party_web"}],
            }
        }
        errors = []
        self.assertIsNone(
            self.validator.applicability_value(
                route, "connection_mode", "/ws/game/**", errors
            )
        )
        self.assertEqual(
            [
                (
                    "/ws/game/** has conflicting applicability values for "
                    "connection_mode: ['trusted_tcp_proxy', 'first_party_web']"
                )
            ],
            errors,
        )

    def test_first_party_ws_and_revoke_operations_are_mutually_exclusive(self):
        for connection_mode, operation, route_name in (
            (
                "first_party_web",
                "connect_token_cookie_revoke",
                "/ws/game/**",
            ),
            (
                "first_party_web",
                "websocket_upgrade",
                "POST /ws/game/connect-token/revoke",
            ),
        ):
            with self.subTest(route_name=route_name):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                if route_name == "/ws/game/**":
                    route = websocket_route(document, connection_mode)
                else:
                    route = route_for(
                        document,
                        "spring-cloud-gateway",
                        route_name,
                    )
                operation_predicate = next(
                    predicate
                    for predicate in route["applicability"]["all_of"]
                    if predicate.get("operation") is not None
                )
                operation_predicate["operation"] = operation
                errors = validate_document(self.validator, document)
                self.assertTrue(
                    any(
                        f"{self.validator.route_label(route)} must declare "
                        "applicability operation"
                        in error
                        for error in errors
                    )
                )

    def test_trusted_tcp_proxy_live_checks_are_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = websocket_route(document, "trusted_tcp_proxy")
        route["required_live_checks"] = []
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "/ws/game/** trusted_tcp_proxy is missing required live checks" in error
                for error in errors
            )
        )

    def test_connect_token_revoke_checks_are_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document,
            "spring-cloud-gateway",
            "POST /ws/game/connect-token/revoke",
        )
        route["required_live_checks"] = ["browser_origin"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "POST /ws/game/connect-token/revoke is missing" in error
                for error in errors
            )
        )

    def test_connect_token_revoke_is_public_and_has_no_onboarding_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document,
            "spring-cloud-gateway",
            "POST /ws/game/connect-token/revoke",
        )
        self.assertEqual("public", route["scope"])
        self.assertEqual("public", route["classification"])
        route["required_live_checks"].append("membership")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "POST /ws/game/connect-token/revoke must require only exact Origin "
                "and anti-CSRF live checks" in error
                for error in errors
            )
        )

    def test_connect_token_revoke_disables_generation_authority(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "spring-cloud-gateway", "POST /ws/game/connect-token/revoke"
        )
        self.assertEqual(
            self.validator.GAMEPLAY_CONNECT_ISSUED_TOKEN_STATE,
            route["issued_token_state"],
        )
        expected = {
            "issuer_authority_generation_applies": False,
            "account_authority_generation_applies": False,
            "tenant_billing_authority_generation_applies": False,
            "membership_authority_generation_applies": False,
        }
        self.assertEqual(
            expected,
            self.validator.REQUIRED_REVOKE_GENERATION_APPLICABILITY,
        )
        for field in expected:
            self.assertFalse(route[field])

        route["membership_authority_generation_applies"] = True
        errors = []
        self.validator.validate_connect_token_revoke_generation_applicability(
            document["routes"], errors
        )
        label = self.validator.route_label(route)
        self.assertIn(
            f"{label} must explicitly set membership_authority_generation_applies=false",
            errors,
        )
        self.assertTrue(
            all(
                "spring-cloud-gateway POST /ws/game/connect-token/revoke" in error
                for error in errors
            )
        )

    def test_gameplay_connect_bounded_registry_and_generation_exception_is_required(
        self,
    ):
        mutations = (
            (
                "issued_token_state",
                "none",
                "issued-token-state exception",
            ),
            (
                "issuer_authority_generation_applies",
                True,
                "issuer_authority_generation_applies",
            ),
            (
                "account_authority_generation_applies",
                True,
                "account_authority_generation_applies",
            ),
        )
        for field, value, expected in mutations:
            with self.subTest(expected=expected):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = next(
                    route
                    for route in document["routes"]
                    if route.get("service") == "spring-cloud-gateway"
                    and route.get("route") == "/ws/game/**"
                    and {"connection_mode": "first_party_web"}
                    in route.get("applicability", {}).get("all_of", [])
                )
                route[field] = value
                errors = []
                self.validator.validate_ws_game_routes(document["routes"], errors)
                self.assertTrue(any(expected in error for error in errors))

    def test_malformed_ws_game_route_counts_do_not_suppress_revoke_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        proxy_route = websocket_route(document, "trusted_tcp_proxy")
        proxy_route["applicability"]["all_of"][0]["connection_mode"] = (
            "malformed_route"
        )
        revoke_route = route_for(
            document,
            "spring-cloud-gateway",
            "POST /ws/game/connect-token/revoke",
        )
        revoke_route["required_live_checks"] = ["browser_origin"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "exactly one first_party_web and one trusted_tcp_proxy" in error
                for error in errors
            )
        )
        self.assertTrue(
            any(
                "POST /ws/game/connect-token/revoke is missing" in error
                for error in errors
            )
        )

    def test_issue_connect_token_replay_fence_checks_are_required(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "IssueConnectToken")
        route["required_live_checks"].remove("replay_admission_fence_match")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "IssueConnectToken is missing required live checks" in error
                for error in errors
            )
        )

    def test_issue_connect_token_requires_selected_tenant_authority_generation(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "IssueConnectToken")
        self.assertTrue(route["tenant_authority_generation_applies"])
        self.assertTrue(route["membership_authority_generation_applies"])
        self.assertTrue(route["membership_version_applies"])
        self.assertTrue(
            self.validator.REQUIRED_ISSUE_CONNECT_TOKEN_CHECKS.issubset(
                set(route["required_live_checks"])
            )
        )

        route["required_live_checks"].remove("tenant_authority_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "IssueConnectToken is missing required live checks" in error
                for error in errors
            )
        )

        route["required_live_checks"].append("target_tenant_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "IssueConnectToken must use tenant_authority_generation rather than "
                "target_tenant_generation" in error
                for error in errors
            )
        )

        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "IssueConnectToken")
        route["required_live_checks"].append("tenant_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "IssueConnectToken must use tenant_authority_generation rather than "
                "tenant_generation" in error
                for error in errors
            )
        )

    def test_malformed_classification_vocabulary_is_reported(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["classifications"][0] = {"invalid": "value"}
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "classifications must be a list of strings" in error for error in errors
            )
        )

    def test_null_classification_vocabulary_is_reported_without_crashing(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["classifications"] = None
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "classifications must be a list of strings" in error for error in errors
            )
        )

    def test_route_classification_lists_and_mappings_are_reported(self):
        for malformed in (["public"], {"name": "public"}):
            with self.subTest(malformed=malformed):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(document, "game-session-service", "WORLDS_PUBLIC")
                route["classification"] = malformed
                errors = validate_document(self.validator, document)
                self.assertEqual(
                    1,
                    sum(
                        error.endswith("classification must be a string")
                        for error in errors
                    ),
                )
                self.assertFalse(
                    any("uses unknown classification" in error for error in errors)
                )

    def test_unknown_route_classification_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "WORLDS_PUBLIC")
        route["classification"] = "not_a_real_classification"
        errors = validate_document(self.validator, document)
        self.assertTrue(any("uses unknown classification" in error for error in errors))

    def test_duplicate_route_requires_applicability(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        duplicate_route = {
            "service": "duplicate-service",
            "route": "GET /duplicate",
            "classification": "public",
        }
        document["routes"].extend(
            [copy.deepcopy(duplicate_route), copy.deepcopy(duplicate_route)]
        )
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "duplicate route entries require explicit applicability" in error
                for error in errors
            )
        )

    def test_duplicate_route_rejects_non_json_applicability(self):
        non_json_value = datetime.date(2026, 7, 31)
        route = {
            "service": "duplicate-service",
            "route": "GET /duplicate",
            "classification": "public",
            "applicability": {"all_of": [{"effective_date": non_json_value}]},
        }
        errors = []
        self.validator.validate_route_variants(
            [route, copy.deepcopy(route)], {"public"}, errors
        )
        self.assertTrue(
            any(
                "duplicate route applicability must be JSON-serializable" in error
                and "date" in error
                for error in errors
            )
        )

    def test_duplicate_route_reports_successful_duplicates_when_another_variant_fails(self):
        valid_route = {
            "service": "duplicate-service",
            "route": "GET /duplicate",
            "classification": "public",
            "applicability": {"all_of": [{"effective_date": "2026-07-31"}]},
        }
        invalid_route = {
            **valid_route,
            "applicability": {
                "all_of": [{"effective_date": datetime.date(2026, 7, 31)}]
            },
        }
        errors = []
        self.validator.validate_route_variants(
            [valid_route, copy.deepcopy(valid_route), invalid_route],
            {"public"},
            errors,
        )
        self.assertIn(
            "duplicate route applicability: duplicate-service|GET /duplicate",
            errors,
        )
        self.assertTrue(
            any("duplicate route applicability must be JSON-serializable" in error for error in errors)
        )

    def test_route_identity_components_are_trimmed_before_comparison(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirement = document["role_assurance"][
            "privileged_control_when_global_role"
        ]["requirements"]["platformAdmin"]
        requirement["applies_to"]["route_identities"] = [
            f" {identity.replace('/', ' / ', 1)} "
            for identity in requirement["applies_to"]["route_identities"]
        ]
        errors = []
        self.validator.validate_role_assurance(document, errors)
        self.assertFalse(
            any("platformAdmin.applies_to.route_identities must equal" in error for error in errors)
        )
        self.assertEqual(
            "service|GET /route",
            self.validator.route_key(
                {"service": " service ", "route": " GET /route "}
            ),
        )
        self.assertEqual(
            "service/GET /route",
            self.validator.route_identity(" service / GET /route ", "identity", errors),
        )
        self.assertEqual([], errors)

    def test_role_assurance_route_identity_trims_route_components(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        expected_identity = next(
            iter(self.validator.PLATFORM_ADMIN_ROLE_ASSURANCE_ROUTE_IDENTITIES)
        )
        service, route_name = expected_identity.split("/", 1)
        route = route_for(document, service, route_name)
        route["service"] = f" {service} "
        route["route"] = f" {route_name} "

        errors = []
        self.validator.validate_role_assurance_route_identities(
            document["routes"], errors
        )

        self.assertEqual([], errors)

    def test_platform_admin_route_identities_compare_as_an_order_independent_set(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirement = document["role_assurance"][
            "privileged_control_when_global_role"
        ]["requirements"]["platformAdmin"]
        existing_identity = next(
            iter(self.validator.PLATFORM_ADMIN_ROLE_ASSURANCE_ROUTE_IDENTITIES)
        )
        expected_identities = {
            existing_identity,
            "test-service/GET /second-route",
        }
        second_identity = next(iter(expected_identities - {existing_identity}))
        second_route = copy.deepcopy(
            route_for(document, *existing_identity.split("/", 1))
        )
        second_route["service"], second_route["route"] = second_identity.split(
            "/", 1
        )
        document["routes"].append(second_route)
        requirement["applies_to"]["route_identities"] = sorted(
            expected_identities, reverse=True
        )

        errors = []
        with patch.object(
            self.validator,
            "PLATFORM_ADMIN_ROLE_ASSURANCE_ROUTE_IDENTITIES",
            expected_identities,
        ):
            self.validator.validate_role_assurance(document, errors)
            self.validator.validate_role_assurance_route_identities(
                document["routes"], errors
            )

        self.assertFalse(
            any("platformAdmin.applies_to.route_identities must equal" in error for error in errors)
        )
        self.assertEqual([], errors)

    def test_join_routes_require_admission_pointer_error(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "game-session-service", "JOIN")
        route.pop("canonical_errors")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "must declare ADMISSION_POINTER_UNAVAILABLE" in error
                for error in errors
            )
        )

    def test_delegated_entitlement_checks_require_account_cutoffs(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetTenantEntitlementsForRuntime"
        )
        policy = next(
            policy
            for policy in route["caller_policies"]
            if policy.get("caller") == "game-session-service"
        )
        policy["required_live_checks"] = [
            "current_token_generation",
            "tenant_generation",
            "membership_generation",
            "membership",
            "runtime_entitlements",
            "conditional_realm_access_grant",
            "grant_version",
        ]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "GetTenantEntitlementsForRuntime game-session policy is missing"
                in error
                for error in errors
            )
        )

    def test_caller_policies_null_and_mapping_values_are_reported(self):
        for malformed in (None, {"caller": "game-session-service"}):
            with self.subTest(malformed=malformed):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(
                    document, "account-service", "GetTenantEntitlementsForRuntime"
                )
                route["caller_policies"] = malformed
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "GetTenantEntitlementsForRuntime caller_policies must be a list",
                    errors,
                )

    def test_game_session_caller_policy_count_remains_exactly_one(self):
        for policy_count in (0, 2):
            with self.subTest(policy_count=policy_count):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                route = route_for(
                    document, "account-service", "GetTenantEntitlementsForRuntime"
                )
                game_policy = next(
                    policy
                    for policy in route["caller_policies"]
                    if policy.get("caller") == "game-session-service"
                )
                policies = [] if policy_count == 0 else [game_policy, dict(game_policy)]
                route["caller_policies"] = policies
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "GetTenantEntitlementsForRuntime must contain exactly one game-session-service caller policy",
                    errors,
                )

    def test_join_route_errors_are_emitted_in_sorted_order(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        join_routes = self.validator.JOIN_ROUTES_REQUIRING_POINTER_ERROR
        self.assertTrue(join_routes)
        for route in document["routes"]:
            if (route.get("service"), route.get("route")) in join_routes:
                route.pop("canonical_errors", None)

        errors = []
        self.validator.validate_join_routes(document["routes"], errors)

        self.assertEqual(
            [
                "account-service JoinPublicProductionMembership must declare ADMISSION_POINTER_UNAVAILABLE",
                "account-service POST /auth/bootstrap/join must declare ADMISSION_POINTER_UNAVAILABLE",
                "game-session-service JOIN must declare ADMISSION_POINTER_UNAVAILABLE",
            ],
            errors,
        )

    def test_role_assurance_requires_one_applies_to_shape(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirement = document["role_assurance"]["privileged_control_when_global_role"][
            "requirements"
        ]["support"]
        requirement["allowed_classifications"] = requirement["applies_to"][
            "route_classifications"
        ]
        del requirement["applies_to"]
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any("support.applies_to must be a mapping" in error for error in errors)
        )
        self.assertTrue(any("one applies_to shape" in error for error in errors))

    def test_platform_admin_assurance_has_exact_issuance_route_without_scope_widening(
        self,
    ):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirement = document["role_assurance"][
            "privileged_control_when_global_role"
        ]["requirements"]["platformAdmin"]
        self.assertEqual(
            ["account-service/IssueHumanOperatorAuthorizationReference"],
            requirement["applies_to"]["route_identities"],
        )
        self.assertNotIn(
            "internal_workload",
            requirement["applies_to"]["route_classifications"],
        )
        self.assertNotIn(
            "internal_workload",
            document["role_assurance"]["privileged_control_when_global_role"][
                "requirements"
            ]["support"]["applies_to"]["route_classifications"],
        )
        self.assertNotIn(
            "internal_workload",
            document["role_assurance"]["privileged_control_when_global_role"][
                "requirements"
            ]["billingAdmin"]["applies_to"]["route_classifications"],
        )

        requirement["applies_to"].pop("route_identities")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "platformAdmin.applies_to.route_identities must equal" in error
                for error in errors
            )
        )

    def test_support_and_billing_admin_cannot_use_route_identities(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for role in ("support", "billingAdmin"):
            with self.subTest(role=role):
                document = copy.deepcopy(baseline)
                document_requirements = document["role_assurance"][
                    "privileged_control_when_global_role"
                ]["requirements"]
                document_requirements[role]["applies_to"]["route_identities"] = [
                    "account-service/IssueHumanOperatorAuthorizationReference"
                ]
                errors = []
                self.validator.validate_role_assurance(document, errors)
                self.assertIn(
                    "role_assurance.privileged_control_when_global_role.requirements."
                    f"{role}.applies_to.route_identities is only allowed for platformAdmin",
                    errors,
                )

    def test_route_identity_shape_is_validated_before_platform_admin_equality(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirement = document["role_assurance"][
            "privileged_control_when_global_role"
        ]["requirements"]["platformAdmin"]
        requirement["applies_to"]["route_identities"] = "not-a-list"
        errors = []
        self.validator.validate_role_assurance(document, errors)
        self.assertIn(
            "role_assurance.privileged_control_when_global_role.requirements."
            "platformAdmin.applies_to.route_identities must be a list of strings",
            errors,
        )
        self.assertNotIn(
            "platformAdmin.applies_to.route_identities must equal",
            "\n".join(errors),
        )

    def test_role_assurance_scope_must_be_non_empty_and_declared(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        for classifications, expected_fragment in (
            ([], "must be a non-empty list of strings"),
            (["not_a_classification"], "outside the classification vocabulary"),
        ):
            with self.subTest(classifications=classifications):
                document = copy.deepcopy(baseline)
                requirement = document["role_assurance"][
                    "privileged_control_when_global_role"
                ]["requirements"]["support"]
                requirement["applies_to"]["route_classifications"] = classifications
                errors = validate_document(self.validator, document)
                self.assertTrue(any(expected_fragment in error for error in errors))

    def test_role_assurance_rejects_unexpected_role_keys(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        requirements = document["role_assurance"][
            "privileged_control_when_global_role"
        ]["requirements"]
        requirements["suport"] = requirements.pop("support")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any("contains unexpected role keys" in error for error in errors)
        )

    def test_role_assurance_requires_canonical_predicate(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["role_assurance"].pop("privileged_control_when_global_role")
        errors = validate_document(self.validator, document)
        self.assertIn(
            "role_assurance.privileged_control_when_global_role must be a mapping",
            errors,
        )
        self.assertTrue(
            any(
                "role_assurance must reference a declared predicate" in error
                for error in errors
            )
        )

    def test_role_assurance_rejects_legacy_vocabulary_shape(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["role_assurance"]["vocabulary"] = {
            "privileged_control_when_global_role": {}
        }
        errors = []
        self.validator.validate_role_assurance(document, errors)
        self.assertIn(
            "role_assurance must use one canonical predicate mapping; vocabulary is not supported",
            errors,
        )

    def test_legacy_target_only_route_declaration_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "POST /auth/bootstrap/join")
        route.pop("route_status")
        route.setdefault("implementation_status", {})["target_only"] = True
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "route_status instead of implementation_status.target_only" in error
                for error in errors
            )
        )

    def test_unknown_route_status_is_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "BillingArtifactsTenant")
        route["route_status"] = "target_only"
        errors = validate_document(self.validator, document)
        self.assertTrue(any("route_status must be one of" in error for error in errors))

    def test_private_receiver_requires_exact_token_and_method_predicates(self):
        baseline = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        mutations = (
            (
                "token_audience",
                "internal",
                (
                    "caller_policies[0] token predicates must exactly match profile "
                    "'game-session-account-delegation'"
                ),
            ),
            (
                "token_issuer",
                "untrusted-service",
                (
                    "caller_policies[0] token predicates must exactly match profile "
                    "'game-session-account-delegation'"
                ),
            ),
            (
                "mtls_identity",
                "game-session-service",
                "caller_policies[0].mtls_identity must be a concrete spiffe:// identity",
            ),
            (
                "method_policy",
                "all_methods",
                "caller_policies[0] must declare method_policy exact_declared_route",
            ),
        )
        for field, value, expected_suffix in mutations:
            with self.subTest(field=field):
                document = copy.deepcopy(baseline)
                route = route_for(
                    document, "account-service", "RefreshGameplayServiceToken"
                )
                route["caller_policies"][0][field] = value
                errors = validate_document(self.validator, document)
                self.assertIn(
                    f"account-service RefreshGameplayServiceToken {expected_suffix}",
                    errors,
                )

    def test_tenant_generation_exception_requires_class_checks(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(document, "account-service", "GetTenantEntitlementsTenant")
        route["required_live_checks"].remove("membership_generation")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any(
                "GetTenantEntitlementsTenant is missing route-class authority checks"
                in error
                for error in errors
            )
        )

    def test_tenant_generation_exception_entries_must_be_mappings(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["tenant_generation_policy"]["exception_allowlist"][
            "billing_safe_tenant"
        ] = "malformed"
        errors = validate_document(self.validator, document)
        self.assertIn(
            "tenant_generation_policy.exception_allowlist.billing_safe_tenant must be a mapping",
            errors,
        )

    def test_invalid_tenant_generation_policy_does_not_skip_route_checks(self):
        for malformed_policy in (None, {"applies_by_default": False}):
            with self.subTest(policy=malformed_policy):
                document = self.validator.yaml.safe_load(
                    MATRIX.read_text(encoding="utf-8")
                )
                document["tenant_generation_policy"] = malformed_policy
                route = next(
                    route
                    for route in document["routes"]
                    if route.get("classification") == "cross_tenant_support_safe"
                )
                route["required_live_checks"] = []
                errors = validate_document(self.validator, document)
                self.assertIn(
                    "tenant_generation_policy must enable applies_by_default",
                    errors,
                )
                self.assertTrue(
                    any(
                        "missing route-class authority checks" in error
                        for error in errors
                    )
                )

    def test_cross_tenant_generation_exceptions_reference_role_assurance_policy(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        exception = document["tenant_generation_policy"]["exception_allowlist"][
            "cross_tenant_support_safe"
        ]
        exception.pop("role_assurance_policy")
        errors = validate_document(self.validator, document)
        self.assertIn(
            "tenant_generation_policy exception cross_tenant_support_safe "
            "must reference privileged_control_when_global_role",
            errors,
        )

    def test_cross_tenant_target_membership_checks_are_rejected(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetSubscriptionCrossTenantSupportSafe"
        )
        route["required_live_checks"].append("membership")
        errors = validate_document(self.validator, document)
        self.assertTrue(
            any("must not require target membership" in error for error in errors)
        )

    def test_entitlement_contract_is_exactly_tenant_bound(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        document["entitlement_contract"]["cross_tenant_inheritance"] = "allowed"
        errors = validate_document(self.validator, document)
        self.assertIn(
            "entitlement_contract.cross_tenant_inheritance must be forbidden", errors
        )

    def test_entitlement_contract_requires_exactly_one_matching_route(self):
        document = self.validator.yaml.safe_load(MATRIX.read_text(encoding="utf-8"))
        route = route_for(
            document, "account-service", "GetTenantEntitlementsForRuntime"
        )
        expected = "matrix must contain exactly one account-service GetTenantEntitlementsForRuntime route"
        for routes in ([], [route, dict(route)]):
            with self.subTest(route_count=len(routes)):
                errors = []
                self.validator.validate_entitlement_contract(document, routes, errors)
                self.assertEqual([expected], errors)


if __name__ == "__main__":
    unittest.main()
