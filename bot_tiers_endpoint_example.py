# Example /api/tiers endpoint for the bot's web server (aiohttp style).
# Adapt the two TODO lines to however bot.py stores links and tiers.
#
# Plugin calls:  GET /api/tiers?uuid=<minecraft uuid>   header: X-Link-Secret
# Must return:   {"tiers": {"sword": "LT3", "crystal": "HT5"}}
# Gamemode keys must match the ids in the plugin's config.yml (lowercase).
# Unlinked player -> return HTTP 404 (plugin shows no tag).

import os
from aiohttp import web

LINK_SECRET = os.getenv("LINK_SECRET", "")

async def api_tiers(request: web.Request) -> web.Response:
    if request.headers.get("X-Link-Secret") != LINK_SECRET:
        return web.json_response({"error": "bad secret"}, status=401)

    uuid = request.query.get("uuid", "").replace("-", "").lower()
    if not uuid:
        return web.json_response({"error": "missing uuid"}, status=400)

    # TODO 1: look up the Discord user linked to this Minecraft uuid
    discord_id = get_discord_id_for_uuid(uuid)          # <- your function
    if discord_id is None:
        return web.json_response({"tiers": {}}, status=404)

    # TODO 2: return that user's current tier per gamemode, e.g. {"sword": "LT3"}
    tiers = get_current_tiers(discord_id)                # <- your function
    return web.json_response({"tiers": tiers})

# Register next to the existing /api/link route:
# app.router.add_get("/api/tiers", api_tiers)
