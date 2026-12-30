// Cloudflare Worker: holds the 0x key and only allows price lookups.
export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const q = url.searchParams;
    if (request.method !== "GET" || url.pathname !== "/swap/allowance-holder/price" ||
        !["1", "8453", "56"].includes(q.get("chainId"))) {
      return new Response("Not allowed", { status: 403 });
    }
    const safe = new URLSearchParams();
    for (const k of ["chainId", "sellToken", "buyToken", "sellAmount"]) safe.set(k, q.get(k) ?? "");
    const res = await fetch(`https://api.0x.org/swap/allowance-holder/price?${safe}`, {
      headers: { "0x-api-key": env.ZEROX_API_KEY, "0x-version": "v2" },
    });
    return new Response(res.body, { status: res.status, headers: { "content-type": "application/json" } });
  },
};
