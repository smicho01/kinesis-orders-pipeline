"""
Kinesis consumer for the Kinesis Orders Pipeline.

Lambda polls the stream through an event source mapping and invokes this
handler with a batch of records. Every order with a total at or above
BIG_ORDER_THRESHOLD is logged as a structured BIG_ORDER line, which can be
searched later in CloudWatch Logs.

Records that cannot be parsed are logged and skipped: retrying them would
never succeed and would block the whole shard (a "poison pill").
"""
import base64
import json
import os

BIG_ORDER_THRESHOLD = float(os.environ.get("BIG_ORDER_THRESHOLD", "500"))


def handler(event, context):
    records = event["Records"]
    big_orders = 0
    invalid = 0

    for record in records:
        try:
            order = json.loads(base64.b64decode(record["kinesis"]["data"]))
            if float(order["totalAmount"]) >= BIG_ORDER_THRESHOLD:
                big_orders += 1
                log_big_order(order, record)
        except (ValueError, KeyError) as error:
            invalid += 1
            print(json.dumps({
                "error": "INVALID_RECORD",
                "sequenceNumber": record["kinesis"]["sequenceNumber"],
                "reason": str(error),
            }))

    print(json.dumps({"processed": len(records), "bigOrders": big_orders, "invalid": invalid}))


def log_big_order(order, record):
    print(json.dumps({
        "alert": "BIG_ORDER",
        "orderId": order["orderId"],
        "customerId": order["customerId"],
        "product": order["product"],
        "totalAmount": order["totalAmount"],
        "partitionKey": record["kinesis"]["partitionKey"],
    }))