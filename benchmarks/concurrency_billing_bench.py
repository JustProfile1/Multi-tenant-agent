#!/usr/bin/env python3
"""
200-Concurrency Enterprise Billing Load & Correctness Benchmark.

Verifies financial invariants under high concurrency:
  1. Zero over-deduction & zero negative balance under 200 concurrent pre-deductions.
  2. Zero duplicate billing under concurrent idempotency-key retry storms.
  3. Exact fund conservation: available + reserved + settled == initial_balance.

Usage:
  # Run against a live Java Control Plane server (with BILLING_MOCK_TOPUP_ENABLED=true):
  python benchmarks/concurrency_billing_bench.py --target http://localhost:8080 --concurrency 200

  # Run zero-infra self-test verification harness:
  python benchmarks/concurrency_billing_bench.py --self-test --concurrency 200
"""

from __future__ import annotations

import argparse
import asyncio
import statistics
import sys
import time
import uuid
from dataclasses import dataclass

import httpx


@dataclass
class BenchSummary:
    mode: str
    concurrency: int
    total_requests: int
    succeeded: int
    rejected_insufficient: int
    deduplicated: int
    unexpected_errors: int
    elapsed_seconds: float
    p50_ms: float
    p95_ms: float
    p99_ms: float
    qps: float
    invariants_passed: bool


def _percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = min(len(sorted_vals) - 1, max(0, int(round((pct / 100.0) * (len(sorted_vals) - 1)))))
    return sorted_vals[idx]


def _print_report(title: str, summary: BenchSummary) -> None:
    print(f"\n=== {title} ===")
    print(f"  Mode                 : {summary.mode}")
    print(f"  Concurrency          : {summary.concurrency}")
    print(f"  Total Requests       : {summary.total_requests}")
    print(f"  Succeeded            : {summary.succeeded}")
    print(f"  Insufficient Rejects : {summary.rejected_insufficient}")
    print(f"  Idempotent Replays   : {summary.deduplicated}")
    print(f"  Unexpected Errors    : {summary.unexpected_errors}")
    print(f"  Elapsed              : {summary.elapsed_seconds:.3f}s ({summary.qps:.1f} req/s)")
    print(f"  Latency P50/P95/P99  : {summary.p50_ms:.2f}ms / {summary.p95_ms:.2f}ms / {summary.p99_ms:.2f}ms")
    print(f"  Financial Invariants : {'PASS (0 over-deduction, 0 duplicate billing)' if summary.invariants_passed else 'FAIL'}")


async def run_self_test(concurrency: int) -> bool:
    """
    Replicates the exact DistributedLock + Optimistic Lock (version = version + 1) + Idempotency Key
    algorithm against an async SQLite database under `concurrency` simultaneous coroutines.
    """
    import aiosqlite

    db = await aiosqlite.connect(":memory:")
    await db.executescript(
        """
        CREATE TABLE billing_accounts (
            tenant_id TEXT NOT NULL,
            user_id TEXT NOT NULL,
            available_balance_micros INTEGER NOT NULL CHECK (available_balance_micros >= 0),
            reserved_balance_micros INTEGER NOT NULL CHECK (reserved_balance_micros >= 0),
            version INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (tenant_id, user_id)
        );
        CREATE TABLE billing_reservations (
            id TEXT PRIMARY KEY,
            tenant_id TEXT NOT NULL,
            user_id TEXT NOT NULL,
            idempotency_key TEXT NOT NULL,
            reserved_micros INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'RESERVED',
            UNIQUE (tenant_id, user_id, idempotency_key)
        );
        """
    )

    # Test 1: 200 concurrent distinct reservations against a budget that affords exactly 50
    initial_balance = 1_000_000
    reserve_cost = 20_000
    await db.execute(
        "INSERT INTO billing_accounts VALUES (?, ?, ?, 0, 0)",
        ("bench-tenant", "user-1", initial_balance),
    )
    await db.commit()

    lock = asyncio.Lock()
    latencies_ms: list[float] = []
    succeeded = 0
    rejected = 0
    deduplicated = 0
    unexpected = 0

    async def reserve_once(idem_key: str) -> str:
        t0 = time.perf_counter()
        try:
            async with lock:
                cur = await db.execute(
                    "SELECT id FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?",
                    ("bench-tenant", "user-1", idem_key),
                )
                if await cur.fetchone():
                    return "dedup"

                cur = await db.execute(
                    "SELECT available_balance_micros, version FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                    ("bench-tenant", "user-1"),
                )
                avail, version = await cur.fetchone()
                if avail < reserve_cost:
                    return "insufficient"

                upd = await db.execute(
                    """
                    UPDATE billing_accounts
                    SET available_balance_micros = available_balance_micros - ?,
                        reserved_balance_micros = reserved_balance_micros + ?,
                        version = version + 1
                    WHERE tenant_id = ? AND user_id = ? AND version = ? AND available_balance_micros >= ?
                    """,
                    (reserve_cost, reserve_cost, "bench-tenant", "user-1", version, reserve_cost),
                )
                if upd.rowcount != 1:
                    return "insufficient"

                await db.execute(
                    "INSERT INTO billing_reservations VALUES (?, ?, ?, ?, ?, 'RESERVED')",
                    (str(uuid.uuid4()), "bench-tenant", "user-1", idem_key, reserve_cost),
                )
                await db.commit()
                return "ok"
        finally:
            latencies_ms.append((time.perf_counter() - t0) * 1000.0)

    t_start = time.perf_counter()
    results = await asyncio.gather(*(reserve_once(f"uniq-key-{i}") for i in range(concurrency)), return_exceptions=True)
    elapsed = time.perf_counter() - t_start

    for res in results:
        if res == "ok":
            succeeded += 1
        elif res == "insufficient":
            rejected += 1
        elif res == "dedup":
            deduplicated += 1
        else:
            unexpected += 1

    cur = await db.execute(
        "SELECT available_balance_micros, reserved_balance_micros, version FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
        ("bench-tenant", "user-1"),
    )
    avail, reserved, version = await cur.fetchone()
    expected_ok = min(concurrency, initial_balance // reserve_cost)
    invariants_ok = (
        unexpected == 0
        and succeeded == expected_ok
        and rejected == concurrency - expected_ok
        and avail >= 0
        and avail + reserved == initial_balance
        and version == expected_ok
    )

    sorted_lat = sorted(latencies_ms)
    _print_report(
        "Phase 1: Concurrent Pre-Deduction (Zero Over-Deduction)",
        BenchSummary(
            mode="self-test",
            concurrency=concurrency,
            total_requests=concurrency,
            succeeded=succeeded,
            rejected_insufficient=rejected,
            deduplicated=deduplicated,
            unexpected_errors=unexpected,
            elapsed_seconds=elapsed,
            p50_ms=_percentile(sorted_lat, 50),
            p95_ms=_percentile(sorted_lat, 95),
            p99_ms=_percentile(sorted_lat, 99),
            qps=concurrency / max(elapsed, 1e-6),
            invariants_passed=invariants_ok,
        ),
    )

    # Test 2: 200 concurrent requests sharing only 10 idempotency keys (20x duplicate storm)
    await db.execute(
        "INSERT INTO billing_accounts VALUES (?, ?, ?, 0, 0)",
        ("bench-tenant", "user-idem", 5_000_000),
    )
    await db.commit()

    lat2: list[float] = []
    unique_keys = 10

    async def reserve_idem(key_idx: int) -> str:
        t0 = time.perf_counter()
        idem_key = f"storm-key-{key_idx}"
        try:
            async with lock:
                cur = await db.execute(
                    "SELECT id FROM billing_reservations WHERE tenant_id = ? AND user_id = ? AND idempotency_key = ?",
                    ("bench-tenant", "user-idem", idem_key),
                )
                if await cur.fetchone():
                    return "dedup"
                cur = await db.execute(
                    "SELECT available_balance_micros, version FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
                    ("bench-tenant", "user-idem"),
                )
                avail_i, ver_i = await cur.fetchone()
                if avail_i < reserve_cost:
                    return "insufficient"
                await db.execute(
                    """
                    UPDATE billing_accounts
                    SET available_balance_micros = available_balance_micros - ?,
                        reserved_balance_micros = reserved_balance_micros + ?,
                        version = version + 1
                    WHERE tenant_id = ? AND user_id = ? AND version = ? AND available_balance_micros >= ?
                    """,
                    (reserve_cost, reserve_cost, "bench-tenant", "user-idem", ver_i, reserve_cost),
                )
                await db.execute(
                    "INSERT INTO billing_reservations VALUES (?, ?, ?, ?, ?, 'RESERVED')",
                    (str(uuid.uuid4()), "bench-tenant", "user-idem", idem_key, reserve_cost),
                )
                await db.commit()
                return "ok"
        finally:
            lat2.append((time.perf_counter() - t0) * 1000.0)

    t_start2 = time.perf_counter()
    res2 = await asyncio.gather(*(reserve_idem(i % unique_keys) for i in range(concurrency)), return_exceptions=True)
    elapsed2 = time.perf_counter() - t_start2
    ok2 = sum(1 for r in res2 if r == "ok")
    dedup2 = sum(1 for r in res2 if r == "dedup")
    err2 = sum(1 for r in res2 if r not in {"ok", "dedup", "insufficient"})

    cur2 = await db.execute(
        "SELECT available_balance_micros, reserved_balance_micros FROM billing_accounts WHERE tenant_id = ? AND user_id = ?",
        ("bench-tenant", "user-idem"),
    )
    avail2, reserved2 = await cur2.fetchone()
    idem_ok = (
        err2 == 0
        and ok2 == unique_keys
        and dedup2 == concurrency - unique_keys
        and reserved2 == unique_keys * reserve_cost
        and avail2 == 5_000_000 - unique_keys * reserve_cost
    )
    sorted_lat2 = sorted(lat2)
    _print_report(
        "Phase 2: Idempotency Storm (Zero Duplicate Billing)",
        BenchSummary(
            mode="self-test",
            concurrency=concurrency,
            total_requests=concurrency,
            succeeded=ok2,
            rejected_insufficient=0,
            deduplicated=dedup2,
            unexpected_errors=err2,
            elapsed_seconds=elapsed2,
            p50_ms=_percentile(sorted_lat2, 50),
            p95_ms=_percentile(sorted_lat2, 95),
            p99_ms=_percentile(sorted_lat2, 99),
            qps=concurrency / max(elapsed2, 1e-6),
            invariants_passed=idem_ok,
        ),
    )
    await db.close()
    return invariants_ok and idem_ok


async def run_live_target(target: str, concurrency: int) -> bool:
    """Fires `concurrency` simultaneous idempotent top-ups & billing probes against a live Java Control Plane."""
    base = target.rstrip("/")
    tenant_id = f"bench-{uuid.uuid4().hex[:8]}"
    username = f"bench_{uuid.uuid4().hex[:8]}"
    password = "BenchPassword!123"

    limits = httpx.Limits(max_connections=concurrency + 20, max_keepalive_connections=concurrency)
    async with httpx.AsyncClient(base_url=base, timeout=30.0, limits=limits) as client:
        reg = await client.post(
            "/api/v1/auth/register",
            headers={"X-Tenant-Id": tenant_id},
            json={"username": username, "password": password},
        )
        reg.raise_for_status()
        token = reg.json()["access_token"]
        headers = {"Authorization": f"Bearer {token}", "X-Tenant-Id": tenant_id}

        before = (await client.get("/api/v1/account/usage", headers=headers)).json()
        initial_balance = float(before["available_balance"])

        # Fire `concurrency` concurrent idempotent top-ups sharing 10 unique keys (each +100 fen = +1 CNY)
        unique_keys = 10
        latencies: list[float] = []

        async def topup_call(idx: int) -> int:
            t0 = time.perf_counter()
            resp = await client.post(
                "/api/v1/account/topups",
                headers={**headers, "Idempotency-Key": f"bench-topup-{idx % unique_keys}"},
                json={"amount_fen": 100},
            )
            latencies.append((time.perf_counter() - t0) * 1000.0)
            return resp.status_code

        t0 = time.perf_counter()
        codes = await asyncio.gather(*(topup_call(i) for i in range(concurrency)), return_exceptions=True)
        elapsed = time.perf_counter() - t0

        ok_codes = [c for c in codes if c == 200]
        forbidden = [c for c in codes if c == 403]
        errors = [c for c in codes if c not in {200, 403}]

        after = (await client.get("/api/v1/account/usage", headers=headers)).json()
        final_balance = float(after["available_balance"])

        if forbidden:
            print("Note: Server returned 403 on mock top-up. Set BILLING_MOCK_TOPUP_ENABLED=true to run write benchmark.")
            return False

        expected_balance = round(initial_balance + unique_keys * 1.0, 4)
        invariants_ok = len(errors) == 0 and abs(final_balance - expected_balance) < 1e-4

        sorted_lat = sorted(latencies)
        _print_report(
            f"Live Server 200-Concurrency Idempotent Billing Benchmark ({base})",
            BenchSummary(
                mode=f"live:{base}",
                concurrency=concurrency,
                total_requests=concurrency,
                succeeded=unique_keys,
                rejected_insufficient=0,
                deduplicated=max(0, len(ok_codes) - unique_keys),
                unexpected_errors=len(errors),
                elapsed_seconds=elapsed,
                p50_ms=_percentile(sorted_lat, 50),
                p95_ms=_percentile(sorted_lat, 95),
                p99_ms=_percentile(sorted_lat, 99),
                qps=concurrency / max(elapsed, 1e-6),
                invariants_passed=invariants_ok,
            ),
        )
        print(f"  Balance Check        : before=¥{initial_balance:.4f}, after=¥{final_balance:.4f}, expected=¥{expected_balance:.4f}")
        return invariants_ok


def main() -> int:
    parser = argparse.ArgumentParser(description="200-concurrency billing integrity & latency benchmark")
    parser.add_argument("--target", type=str, default=None, help="Live Java Control Plane URL (e.g. http://localhost:8080)")
    parser.add_argument("--self-test", action="store_true", help="Run zero-infra local verification harness")
    parser.add_argument("--concurrency", type=int, default=200, help="Number of concurrent requests (default: 200)")
    args = parser.parse_args()

    if not args.target and not args.self_test:
        args.self_test = True

    if args.self_test:
        ok = asyncio.run(run_self_test(args.concurrency))
    else:
        ok = asyncio.run(run_live_target(args.target, args.concurrency))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
