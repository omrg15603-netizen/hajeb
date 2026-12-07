# Hajeb

An Android adult-content blocker with no UI at all: no launcher icon, no screens. Everything is
set up and controlled from adb. Built on GitHub Actions, debug APK only, no signing key needed.

It has two independent ways to block:

1. **Private DNS, enforced through Device Owner.** Android resolves every domain through a
   filtering DNS-over-TLS resolver. Uses **no VPN slot**, so another VPN can still be used.
2. **Local filter.** A `VpnService` that checks every DNS query against a blocklist on the
   phone. This one holds Android's single VPN slot while it runs.

## Install

    adb install -r hajeb-debug.apk

There is nothing to open. The app has no launcher entry.

## Privileged route: Dhizuku (recommended, uses no VPN slot)

This app does not need to be Device Owner itself. Dhizuku holds Device Owner and lends the
privilege to apps that ask. If Dhizuku is not on the phone, the privileged commands answer with
an error and the local filter below still works.

One-time permission grant. The consent dialog belongs to Dhizuku, so the app needs no screen:

    am broadcast -a com.hajeb.blocker.REQUEST_DHIZUKU -n com.hajeb.blocker/.ConfigReceiver

then tap Allow in Dhizuku's dialog. That is the whole grant. (Run the command from adb, or from
a terminal app with Shizuku, since there is no UI in this app.)

Then:

    # enforce a filtering resolver over DNS-over-TLS, uses no VPN slot
    am broadcast -a com.hajeb.blocker.SET_PRIVATE_DNS --es host family.adguard-dns.com -n com.hajeb.blocker/.ConfigReceiver

    # block uninstall: factory reset becomes the only way out
    am broadcast -a com.hajeb.blocker.BLOCK_UNINSTALL -n com.hajeb.blocker/.ConfigReceiver

Free resolvers that filter adult content (all answer DNS-over-TLS on port 853):

| Hostname | Who |
| --- | --- |
| `family.adguard-dns.com` | AdGuard family protection, also blocks ads |
| `family-filter-dns.cleanbrowsing.org` | CleanBrowsing family filter |
| `family.cloudflare-dns.com` | Cloudflare for Families (1.1.1.3) |

For your own blocklist, make a free NextDNS profile, add domains and blocklists there, and use
the hostname NextDNS gives you (`xxxxxx.dns.nextdns.io`). Free tier allows 300k queries a month.

How it works: the app binds a small service into Dhizuku's Device Owner process, and the
DevicePolicyManager calls run there. The Device Owner admin on the phone stays Dhizuku's own
(`com.rosan.dhizuku/.server.DhizukuDAReceiver`); this app never becomes an admin.

## Undo everything

Order matters, and the first step is in Dhizuku, not here:

    # 1. give Private DNS back to Android's default
    am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver

    # 2. stop the local filter if it is running
    am stopservice -n com.hajeb.blocker/.DnsVpnService

    # 3. remove the app
    adb uninstall com.hajeb.blocker

Uninstall blocking, if it was turned on, makes step 3 fail until it is undone. Undo it with
`CLEAR_PRIVATE_DNS`-style access to Dhizuku: open Dhizuku, or ask for the app to be unblocked
before removing it. If the phone refuses the uninstall, that is the block doing its job.

To remove Dhizuku itself and give Device Owner up: open Dhizuku, tap Deactivate, confirm. Only
after that can Dhizuku be uninstalled. `dpm remove-active-admin` does not work on a device
owner, and a factory reset also clears it.

What is and is not affected:

- Nothing here touches your accounts, files or other apps.
- Uninstalling this app loses only its own state: domains added with ADD_DOMAINS and counters.
- Uninstall blocking covers this app only.
- A factory reset removes all of it.

## Local filter (uses the VPN slot while it runs)

    # grant VPN consent once, so nothing has to be tapped on the phone
    adb shell appops set com.hajeb.blocker ACTIVATE_VPN allow

    adb shell am start-foreground-service -n com.hajeb.blocker/.DnsVpnService
    adb shell am stopservice -n com.hajeb.blocker/.DnsVpnService

How it works: the VPN takes only traffic to its own DNS address (`10.111.222.2`), which Android
uses as the system resolver while it is up. Ordinary traffic keeps using the normal network
path and nothing is proxied. Queries are checked against `app/src/main/assets/blocklist.txt`
with suffix matching (`pornhub.com` also covers `www.pornhub.com`); blocked names get NXDOMAIN
straight away, everything else is forwarded to `1.1.1.1` then `9.9.9.9`. Nothing sets it as an
always-on VPN, so it never locks the VPN slot.

Add domains without rebuilding:

    adb shell am broadcast -a com.hajeb.blocker.ADD_DOMAINS --es domains "one.com,two.com" -n com.hajeb.blocker/.ConfigReceiver

## What happens while another VPN is connected

Plainly, filtering is not guaranteed then:

- **Private DNS route.** When a VPN is up it usually supplies its own DNS servers, and those
  win over the Private DNS hostname. Blocking may stop completely while that VPN is connected,
  and what happens instead is whatever that VPN does. It is not a filter that rides along under
  other VPNs.
- **Local filter route.** It cannot run at the same time as another VPN at all. Android has one
  VPN slot; starting another VPN replaces it, and blocking stops until the filter is started
  again.

Neither route filters inside an app that uses its own encrypted DNS (DNS-over-HTTPS), and the
local filter handles UDP DNS only, not TCP.

## Status

    adb shell am broadcast -a com.hajeb.blocker.STATUS -n com.hajeb.blocker/.ConfigReceiver

prints one line back through `am broadcast`: filter on or off, rules loaded, queries blocked,
last blocked domain, device owner, uninstall blocked, and the Private DNS state.

## Build

Every push to `main` builds an APK on GitHub Actions and attaches it to a release. Locally:

    gradle :app:assembleDebug

## Limits worth knowing

- DNS filtering works on names. Content served from a domain that is not on the list gets
  through.
- Do not run both routes at once: Private DNS set to a hostname bypasses the local filter's own
  resolver.
- While the local filter runs, Android shows its foreground-service notification. That is the
  only visible trace.
- The NSFW screenshot model is not in this build. It is the next phase.
