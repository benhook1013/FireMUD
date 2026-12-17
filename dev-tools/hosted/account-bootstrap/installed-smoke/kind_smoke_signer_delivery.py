"""Deliver one Account-owned readiness plan through the pinned test harness identity."""

import argparse
import re
from pathlib import Path

import grpc
from google.protobuf.empty_pb2 import Empty
from google.protobuf.wrappers_pb2 import StringValue


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--plan", required=True)
    parser.add_argument("--identity-dir", type=Path, default=Path("/fixture-readiness-tls"))
    args = parser.parse_args()
    if not 0 < args.port <= 65535 or not re.fullmatch(r"[0-9a-f-]{36}:[0-9a-f]{64}", args.plan):
        raise ValueError("The exact current fixture plan and a loopback forward port are required")
    identity = args.identity_dir.resolve(strict=True)
    credentials = grpc.ssl_channel_credentials(
        (identity / "ca.crt").read_bytes(),
        (identity / "tls.key").read_bytes(),
        (identity / "tls.crt").read_bytes(),
    )
    with grpc.secure_channel(
        f"127.0.0.1:{args.port}",
        credentials,
        options=[("grpc.ssl_target_name_override", "account-service")],
    ) as channel:
        deliver = channel.unary_unary(
            "/account.v1.AccountFixtureReadinessDeliveryService/DeliverCurrentPlan",
            request_serializer=StringValue.SerializeToString,
            response_deserializer=Empty.FromString,
        )
        try:
            deliver(StringValue(value=args.plan), timeout=55)
        except grpc.RpcError as failure:
            raise RuntimeError(f"Installed signer readiness delivery ended with {failure.code().name}") from None


if __name__ == "__main__":
    main()
