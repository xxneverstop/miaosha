"""Verify warmup, reservation fencing and quarantine against the dedicated disposable Redis container."""
import pathlib
import subprocess
import uuid

CONTAINER = "miaosha-recovery-it-redis"
DIR = pathlib.Path(__file__).resolve().parents[2] / "src/main/resources/redis"
ITEM = str(100_000_000 + uuid.uuid4().int % 100_000_000)
PROMO = ITEM
OTHER = str(int(PROMO) + 200_000_000)
STOCK = "promo_item_stock_" + ITEM
FLAG = "promo_item_stock_invalid_" + ITEM
BASELINE = "promo_item_stock_baseline_" + ITEM
REVIEW = "promo_item_stock_review_" + ITEM
DOOR = "promo_door_count_" + PROMO
OTHER_DOOR = "promo_door_count_" + OTHER
RECEIPTS = ["promo_stock_reservation_" + uuid.uuid4().hex for _ in range(4)]
KEYS = [STOCK, FLAG, BASELINE, REVIEW, DOOR, OTHER_DOOR, *RECEIPTS]


def redis(*args):
    output = subprocess.check_output(["docker", "exec", CONTAINER, "redis-cli", "--raw", "-n", "10", *args], timeout=10)
    return output.decode("utf-8").strip()


def script(name, key, *args):
    lua = (DIR / name).read_text(encoding="utf-8")
    return redis("EVAL", lua, "5", STOCK, FLAG, BASELINE, key, REVIEW, *args)


def reserve(operation, receipt, amount="1"):
    return script("stock-reservation.lua", receipt, operation, ITEM, amount, PROMO)


def main():
    assert redis("EXISTS", *KEYS) == "0", "Test fixture keys must start empty"
    try:
        assert script("stock-token.lua", DOOR, PROMO) == "0"
        assert redis("EXISTS", DOOR) == "0"
        assert script("stock-publish.lua", DOOR, PROMO, "1") == "1"
        assert script("stock-token.lua", DOOR, PROMO) == "1"
        assert redis("GET", DOOR) == "4"
        first, closed, bad_type, mismatch = RECEIPTS
        assert reserve("reserve", first) == "1"
        assert reserve("reserve", first) == "1"
        assert reserve("check", first) == "1"
        assert script("stock-publish.lua", DOOR, PROMO, "10") == "0"
        assert script("stock-publish.lua", OTHER_DOOR, OTHER, "10") == "-1"
        assert redis("MGET", STOCK, FLAG, DOOR).splitlines() == ["0", "true", "4"]
        assert reserve("release", first) == "1"
        assert reserve("release", first) == "1"
        assert redis("GET", STOCK) == "1"
        assert reserve("release", closed) == "1"
        assert reserve("reserve", closed) == "-1"
        redis("DEL", DOOR)
        assert script("stock-publish.lua", DOOR, PROMO, "10") == "-1"
        assert redis("EXISTS", DOOR) == "0"
        redis("SET", DOOR, "4")  # Restore only this fixture for the independent key-type case.
        redis("LPUSH", FLAG, "bad-type")
        assert reserve("reserve", bad_type) == "-3"
        assert redis("GET", STOCK) == "1" and redis("EXISTS", bad_type) == "0"
        assert redis("EXISTS", REVIEW) == "1"
        redis("DEL", REVIEW, FLAG)  # Simulate operator review on the isolated fixture.
        redis("SET", mismatch, "R:999:1")
        assert reserve("release", mismatch) == "-3"
        assert redis("GET", STOCK) == "1" and redis("GET", mismatch) == "R:999:1"
        assert reserve("release", first) == "-3"  # Quarantine blocks other automatic writes for this item.
    finally:
        redis("DEL", *KEYS)
    assert redis("EXISTS", *KEYS) == "0"
    print("Redis integration passed: guarded warmup, door, stock at zero, fencing, idempotent release and quarantine")


if __name__ == "__main__":
    main()
