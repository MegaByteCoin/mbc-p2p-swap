import modal
import sqlite3
import time
import urllib.request
import json
from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

app = modal.App("mbc-p2p-swap")
volume = modal.Volume.from_name("mbc-p2p-swap-data", create_if_missing=True)

image = modal.Image.debian_slim().pip_install("fastapi", "pydantic", "uvicorn")
web_app = FastAPI(title="MBC P2P Swap API")

web_app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)

DB_PATH = "/data/p2p_swap.db"
MBC_NODE_URL = "https://" + "oleksandr-dmytrovych-denisov--mbc-node-1-web.modal.run"


def get_db():
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    return conn


def init_db():
    conn = get_db()
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS users (
            user_id TEXT PRIMARY KEY,
            mbc_balance REAL DEFAULT 0.0,
            mbc_frozen REAL DEFAULT 0.0
        );
        CREATE TABLE IF NOT EXISTS orders (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            seller_id TEXT NOT NULL,
            buyer_id TEXT,
            mbc_amount REAL NOT NULL,
            target_coin TEXT NOT NULL,
            target_amount REAL NOT NULL,
            target_address TEXT NOT NULL,
            status TEXT DEFAULT 'OPEN',
            txid TEXT,
            created_at INTEGER
        );
        CREATE TABLE IF NOT EXISTS processed_mbc_txs (
            tx_hash TEXT PRIMARY KEY
        );
    """)
    conn.commit()
    conn.close()


class CreateOrderReq(BaseModel):
    seller_id: str
    mbc_amount: float
    target_coin: str  # DOGE, LTC, USDT
    target_amount: float
    target_address: str


class TakeOrderReq(BaseModel):
    order_id: int
    buyer_id: str


class ConfirmTxReq(BaseModel):
    order_id: int
    txid: str


def check_blockchain_tx(coin: str, address: str, min_amount: float, txid: str) -> bool:
    coin = coin.upper()
    try:
        if coin in ("DOGE", "LTC"):
            chain = "doge" if coin == "DOGE" else "ltc"
            url = "https://" + "blockcypher.com" + f"/v1/{chain}/main/txs/{txid}"
            req = urllib.request.urlopen(url, timeout=10)
            data = json.loads(req.read().decode())
            for out in data.get("outputs", []):
                if address in out.get("addresses", []):
                    received = out.get("value", 0) / 1e8
                    if received >= min_amount * 0.99:
                        return True
        elif coin == "USDT":
            payload = json.dumps({
                "jsonrpc": "2.0",
                "method": "eth_getTransactionReceipt",
                "params": [txid],
                "id": 1
            }).encode()
            rpc_url = "https://" + "bsc-dataseed.binance.org/"
            req = urllib.request.Request(
                rpc_url,
                data=payload,
                headers={"Content-Type": "application/json"}
            )
            resp = json.loads(urllib.request.urlopen(req, timeout=10).read().decode())
            receipt = resp.get("result")
            if receipt and receipt.get("status") == "0x1":
                clean_addr = address.lower().replace("0x", "")
                usdt_contract = "0x55d398326f99059ff775485246999027b3197955"
                for log in receipt.get("logs", []):
                    topics = log.get("topics", [])
                    if (
                        log.get("address", "").lower() == usdt_contract
                        and len(topics) >= 3
                        and clean_addr in topics[2].lower()
                    ):
                        received_usdt = int(log.get("data", "0x0"), 16) / 1e18
                        if received_usdt >= min_amount * 0.99:
                            return True
    except Exception:
        return False
    return False


@web_app.on_event("startup")
def startup():
    init_db()
    volume.commit()


@web_app.get("/")
def health():
    return {"status": "online", "app": "MBC P2P Swap"}


@web_app.get("/balance/{user_id}")
def get_balance(user_id: str):
    conn = get_db()
    conn.execute("INSERT OR IGNORE INTO users (user_id, mbc_balance, mbc_frozen) VALUES (?, 0, 0)", (user_id,))
    conn.commit()
    user = conn.execute("SELECT * FROM users WHERE user_id = ?", (user_id,)).fetchone()
    conn.close()
    return dict(user)


@web_app.post("/deposit/sync")
def sync_mbc_deposit(user_id: str, escrow_pool_address: str):
    try:
        resp = urllib.request.urlopen(f"{MBC_NODE_URL}/chain", timeout=10)
        chain_data = json.loads(resp.read().decode())
    except Exception:
        raise HTTPException(502, "Нода MBC временно недоступна")

    conn = get_db()
    conn.execute("INSERT OR IGNORE INTO users (user_id, mbc_balance, mbc_frozen) VALUES (?, 0, 0)", (user_id,))
    credited = 0.0

    for block in chain_data.get("chain", []):
        for idx, tx in enumerate(block.get("transactions", [])):
            if tx.get("from") == user_id and tx.get("to") == escrow_pool_address:
                tx_id = f"{block['index']}_{idx}_{tx['from']}_{tx['amount']}"
                exists = conn.execute("SELECT 1 FROM processed_mbc_txs WHERE tx_hash = ?", (tx_id,)).fetchone()
                if not exists:
                    amt = float(tx["amount"])
                    conn.execute("INSERT INTO processed_mbc_txs (tx_hash) VALUES (?)", (tx_id,))
                    conn.execute("UPDATE users SET mbc_balance = mbc_balance + ? WHERE user_id = ?", (amt, user_id))
                    credited += amt

    conn.commit()
    user = conn.execute("SELECT * FROM users WHERE user_id = ?", (user_id,)).fetchone()
    conn.close()
    volume.commit()
    return {"credited": credited, "balance": dict(user)}


@web_app.get("/orders")
def list_orders():
    conn = get_db()
    rows = conn.execute(
        "SELECT id, seller_id, mbc_amount, target_coin, target_amount, status, created_at FROM orders WHERE status = 'OPEN' ORDER BY id DESC"
    ).fetchall()
    conn.close()
    return {"orders": [dict(r) for r in rows]}


@web_app.post("/orders/create")
def create_order(req: CreateOrderReq):
    if req.target_coin.upper() not in ("DOGE", "LTC", "USDT"):
        raise HTTPException(400, "Поддерживаются только DOGE, LTC, USDT")
    conn = get_db()
    user = conn.execute("SELECT * FROM users WHERE user_id = ?", (req.seller_id,)).fetchone()
    if not user or user["mbc_balance"] < req.mbc_amount:
        conn.close()
        raise HTTPException(400, "Недостаточно MBC для заморозки в эскроу")

    conn.execute(
        "UPDATE users SET mbc_balance = mbc_balance - ?, mbc_frozen = mbc_frozen + ? WHERE user_id = ?",
        (req.mbc_amount, req.mbc_amount, req.seller_id)
    )
    cur = conn.execute(
        """INSERT INTO orders (seller_id, mbc_amount, target_coin, target_amount, target_address, status, created_at)
           VALUES (?, ?, ?, ?, ?, 'OPEN', ?)""",
        (req.seller_id, req.mbc_amount, req.target_coin.upper(), req.target_amount, req.target_address, int(time.time()))
    )
    order_id = cur.lastrowid
    conn.commit()
    conn.close()
    volume.commit()
    return {"status": "OPEN", "order_id": order_id}


@web_app.post("/orders/take")
def take_order(req: TakeOrderReq):
    conn = get_db()
    order = conn.execute("SELECT * FROM orders WHERE id = ?", (req.order_id,)).fetchone()
    if not order or order["status"] != "OPEN":
        conn.close()
        raise HTTPException(400, "Ордер недоступен")

    conn.execute(
        "UPDATE orders SET status = 'LOCKED', buyer_id = ? WHERE id = ?",
        (req.buyer_id, req.order_id)
    )
    conn.commit()
    conn.close()
    volume.commit()
    return {
        "status": "LOCKED",
        "target_coin": order["target_coin"],
        "target_amount": order["target_amount"],
        "target_address": order["target_address"]
    }


@web_app.post("/orders/confirm")
def confirm_tx(req: ConfirmTxReq):
    conn = get_db()
    order = conn.execute("SELECT * FROM orders WHERE id = ?", (req.order_id,)).fetchone()
    if not order or order["status"] != "LOCKED":
        conn.close()
        raise HTTPException(400, "Сделка не активна")

    verified = check_blockchain_tx(
        order["target_coin"], order["target_address"], order["target_amount"], req.txid
    )
    if not verified:
        conn.close()
        raise HTTPException(400, "Транзакция пока не подтверждена в сети")

    conn.execute(
        "UPDATE users SET mbc_frozen = mbc_frozen - ? WHERE user_id = ?",
        (order["mbc_amount"], order["seller_id"])
    )
    conn.execute(
        "INSERT OR IGNORE INTO users (user_id, mbc_balance, mbc_frozen) VALUES (?, 0, 0)",
        (order["buyer_id"],)
    )
    conn.execute(
        "UPDATE users SET mbc_balance = mbc_balance + ? WHERE user_id = ?",
        (order["mbc_amount"], order["buyer_id"])
    )
    conn.execute(
        "UPDATE orders SET status = 'COMPLETED', txid = ? WHERE id = ?",
        (req.txid, req.order_id)
    )
    conn.commit()
    conn.close()
    volume.commit()
    return {"status": "COMPLETED", "mbc_released": order["mbc_amount"]}


@app.function(
    image=image,
    volumes={"/data": volume},
    cpu=0.125,
    memory=128,
    scaledown_window=30
)
@modal.asgi_app()
def fastapi_app():
    return web_app
