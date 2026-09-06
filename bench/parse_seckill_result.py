#!/usr/bin/env python3
"""Merge k6 seckill metrics and the isolated voucher reconciliation snapshot."""

import argparse
import json
from pathlib import Path


def metric(summary, name, key="count", default=0):
    return summary.get("metrics", {}).get(name, {}).get("values", {}).get(key, default)


def payload(path):
    value = json.loads(Path(path).read_text(encoding="utf-8-sig"))
    return value.get("data", value)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--summary", required=True)
    parser.add_argument("--status", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--mode", choices=("capacity", "finite"), required=True)
    parser.add_argument("--stock", type=int, required=True)
    parser.add_argument("--target-rps", type=int, default=0)
    parser.add_argument("--duration-seconds", type=int, default=0)
    parser.add_argument("--iterations", type=int, default=0)
    parser.add_argument("--drain-seconds", type=float, required=True)
    args = parser.parse_args()

    summary = json.loads(Path(args.summary).read_text(encoding="utf-8"))
    status = payload(args.status)
    requests = int(metric(summary, "http_reqs"))
    dropped = int(metric(summary, "dropped_iterations"))
    accepted = int(metric(summary, "seckill_accepted"))
    rollback_ok = int(status.get("reservationRollbackOk", 0) or 0)
    reservation_success = int(status.get("reservationSuccess", 0) or 0)
    effective_reservations = reservation_success - rollback_ok
    ordered_users = int(status.get("orderedSetSize", 0) or 0)
    database_orders = int(status.get("databaseOrders", 0) or 0)
    distinct_users = int(status.get("databaseDistinctUsers", 0) or 0)
    expected_arrivals = (args.target_rps * args.duration_seconds
                         if args.mode == "capacity" else args.iterations)
    attainment = requests / expected_arrivals if expected_arrivals else 0
    sold_out = int(metric(summary, "seckill_sold_out"))
    duplicate = int(metric(summary, "seckill_duplicate"))
    uncertain_responses = int(metric(summary, "seckill_uncertain"))
    auth_failed = int(metric(summary, "seckill_auth_failed"))
    business_failed = int(metric(summary, "seckill_business_failed"))
    malformed_responses = int(metric(summary, "seckill_malformed_response"))
    token_exhausted = int(metric(summary, "seckill_token_exhausted"))
    accepted_p99 = metric(summary, "seckill_accepted_latency", "p(99)", None)
    clean_client_result = (
        duplicate == 0
        and uncertain_responses == 0
        and auth_failed == 0
        and business_failed == 0
        and malformed_responses == 0
        and token_exhausted == 0
    )

    normal_equations_pass = (
        int(status.get("mqSendUncertain", 0) or 0) == 0
        and int(status.get("reservationRollbackFailed", 0) or 0) == 0
        and int(status.get("orderPersistFailed", 0) or 0) == 0
        and accepted == effective_reservations
        and int(status.get("mqSendOk", 0) or 0) == effective_reservations
        and ordered_users == effective_reservations
        and database_orders == effective_reservations
        and distinct_users == database_orders
    )
    capacity_pass = (
        args.mode != "capacity"
        or (
            attainment >= 0.98
            and dropped / expected_arrivals <= 0.02
            and requests == accepted
            and sold_out == 0
            and clean_client_result
            and accepted_p99 is not None
            and float(accepted_p99) <= 100
        )
    )
    finite_pass = (
        args.mode != "finite"
        or (
            requests == args.iterations
            and dropped == 0
            and accepted == min(args.stock, args.iterations)
            and sold_out == max(0, args.iterations - args.stock)
            and clean_client_result
        )
    )

    result = {
        "mode": args.mode,
        "voucherId": status.get("voucherId"),
        "stock": args.stock,
        "expectedArrivals": expected_arrivals,
        "httpRequests": requests,
        "attainment": round(attainment, 6),
        "droppedIterations": dropped,
        "accepted": accepted,
        "soldOut": sold_out,
        "duplicate": duplicate,
        "uncertainResponses": uncertain_responses,
        "authFailed": auth_failed,
        "businessFailed": business_failed,
        "malformedResponses": malformed_responses,
        "tokenExhausted": token_exhausted,
        "acceptedP99Ms": accepted_p99,
        "reservationSuccess": reservation_success,
        "rollbackOk": rollback_ok,
        "effectiveReservations": effective_reservations,
        "mqSendOk": int(status.get("mqSendOk", 0) or 0),
        "mqSendUncertain": int(status.get("mqSendUncertain", 0) or 0),
        "redisStock": status.get("redisStock"),
        "orderedSetSize": ordered_users,
        "databaseOrders": database_orders,
        "databaseDistinctUsers": distinct_users,
        "drainSeconds": args.drain_seconds,
        "normalEquationsPass": normal_equations_pass,
        "capacitySloPass": capacity_pass,
        "finiteCorrectnessPass": finite_pass,
        "passed": normal_equations_pass and capacity_pass and finite_pass,
    }
    Path(args.output).write_text(
        json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
