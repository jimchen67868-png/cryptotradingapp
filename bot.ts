// Paper-trading bot: WETH/USDC on Base. No wallet, no private key, no real trades.
// Run (Node 24+):
//   ZEROX_API_KEY=... BUY_BELOW=... SELL_ABOVE=... STOP_LOSS=... node bot.ts
// Stop: press Ctrl+C, or create a file named STOP in this folder.
import { createServer } from "node:http";
import { existsSync, readFileSync, writeFileSync } from "node:fs";

const USDC = "0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913";
const WETH = "0x4200000000000000000000000000000000000006";

function num(name: string, fallback?: number): number {
  const v = Number(process.env[name] ?? fallback);
  if (!Number.isFinite(v) || v <= 0) throw new Error(`Set ${name} to a positive number`);
  return v;
}

const KEY = process.env.ZEROX_API_KEY;
if (!KEY) throw new Error("Set ZEROX_API_KEY");
const TOKEN = process.env.BOT_TOKEN;
if (!TOKEN) throw new Error("Set BOT_TOKEN (a password for the app)");
const TRADE_USDC = num("TRADE_USDC", 50);
const MAX_DAILY_LOSS = num("MAX_DAILY_LOSS", 10);
const INTERVAL_S = num("INTERVAL_S", 30);

type Config = { buyBelow: number; sellAbove: number; stopLoss: number; paused: boolean };
type State = { usdc: number; eth: number; cost: number; day: string; dayPnl: number };
const FILE = "state.json";
const state: State = existsSync(FILE)
  ? JSON.parse(readFileSync(FILE, "utf8"))
  : { usdc: 1000, eth: 0, cost: 0, day: "", dayPnl: 0 };

// Returns how much of buyToken you would get, in base units.
// Prices saved from the app win over the environment variables.
const file = existsSync("config.json") ? JSON.parse(readFileSync("config.json", "utf8")) : null;
let cfg: Config = file ?? {
  buyBelow: num("BUY_BELOW"), sellAbove: num("SELL_ABOVE"), stopLoss: num("STOP_LOSS"), paused: false,
};
const valid = (c: Config) =>
  [c.buyBelow, c.sellAbove, c.stopLoss].every((v) => Number.isFinite(v) && v > 0) &&
  c.stopLoss < c.buyBelow && c.buyBelow < c.sellAbove && typeof c.paused === "boolean";
if (!valid(cfg)) throw new Error("Need STOP_LOSS < BUY_BELOW < SELL_ABOVE");

const log: string[] = [];
function note(...parts: string[]) {
  const line = `${new Date().toLocaleTimeString()} ${parts.join(" ")}`;
  console.log(line);
  log.push(line);
  if (log.length > 30) log.shift();
}

createServer(async (req, res) => {
  if (req.headers["x-token"] !== TOKEN) { res.writeHead(401).end(); return; }
  try {
    if (req.method === "POST" && req.url === "/config") {
      let body = "";
      for await (const chunk of req) {
        body += chunk;
        if (body.length > 1000) throw new Error("Too large");
      }
      const next = { ...cfg, ...JSON.parse(body) };
      if (!valid(next)) throw new Error("Bad prices");
      cfg = next;
      writeFileSync("config.json", JSON.stringify(cfg));
      note("Settings updated");
    }
    res.end(JSON.stringify({ ...cfg, ...state, log }));
  } catch { res.writeHead(400).end(); }
}).listen(8787, "127.0.0.1");

async function quote(sellToken: string, buyToken: string, sellAmount: bigint) {
  const q = new URLSearchParams({
    chainId: "8453", sellToken, buyToken, sellAmount: sellAmount.toString(),
  });
  const res = await fetch(`https://api.0x.org/swap/allowance-holder/price?${q}`, {
    headers: { "0x-api-key": KEY!, "0x-version": "v2" },
    signal: AbortSignal.timeout(10_000),
  });
  if (!res.ok) throw new Error(`0x error ${res.status}: ${await res.text()}`);
  const data = await res.json();
  if (!data.liquidityAvailable) throw new Error("No liquidity");
  return Number(data.buyAmount);
}

async function tick() {
  const today = new Date().toISOString().slice(0, 10);
  if (state.day !== today) { state.day = today; state.dayPnl = 0; }

  if (state.eth === 0) {
    const got = (await quote(USDC, WETH, BigInt(Math.round(TRADE_USDC * 1e6)))) / 1e18;
    const price = TRADE_USDC / got;
    note("buy price", price.toFixed(2));
    // No buying under the stop-loss, or after hitting the daily loss cap.
    if (!cfg.paused && price <= cfg.buyBelow && price > cfg.stopLoss &&
        state.dayPnl > -MAX_DAILY_LOSS && state.usdc >= TRADE_USDC) {
      state.usdc -= TRADE_USDC;
      state.eth = got;
      state.cost = TRADE_USDC;
      note("PAPER BUY", got.toFixed(6), "ETH");
    }
  } else {
    const wei = BigInt(Math.floor(state.eth * 1e18));
    const value = (await quote(WETH, USDC, wei)) / 1e6;
    const price = value / state.eth;
    note("sell price", price.toFixed(2));
    if (price >= cfg.sellAbove || price <= cfg.stopLoss) {
      const pnl = value - state.cost;
      state.usdc += value;
      state.dayPnl += pnl;
      state.eth = 0;
      state.cost = 0;
      note("PAPER SELL, profit/loss", pnl.toFixed(2), "USDC");
    }
  }
  writeFileSync(FILE, JSON.stringify(state, null, 2));
}

while (!existsSync("STOP")) {
  try { await tick(); }
  catch (e) { console.error((e as Error).message); }
  await new Promise((r) => setTimeout(r, INTERVAL_S * 1000));
}
console.log("Stopped.");
process.exit(0);
