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

## Device Owner (needed for enforcement and uninstall blocking)

Android refuses to hand out Device Owner while any account is on the phone, so this means
removing every account or a factory reset first, then:

    adb shell dpm set-device-owner com.hajeb.blocker/.AdminReceiver

Then:

    # block uninstall: factory reset becomes the only way out
    adb shell am broadcast -a com.hajeb.blocker.BLOCK_UNINSTALL -n com.hajeb.blocker/.ConfigReceiver

    # enforce a filtering resolver over DNS-over-TLS, uses no VPN slot
    adb shell am broadcast -a com.hajeb.blocker.SET_PRIVATE_DNS --es host family.adguard-dns.com -n com.hajeb.blocker/.ConfigReceiver

Free resolvers that filter adult content (all answer DNS-over-TLS on port 853):

| Hostname | Who |
| --- | --- |
| `family.adguard-dns.com` | AdGuard family protection, also blocks ads |
| `family-filter-dns.cleanbrowsing.org` | CleanBrowsing family filter |
| `family.cloudflare-dns.com` | Cloudflare for Families (1.1.1.3) |

For your own blocklist, make a free NextDNS profile, add domains and blocklists there, and use
the hostname NextDNS gives you (`xxxxxx.dns.nextdns.io`). Free tier allows 300k queries a month.

## Undo everything

One command puts the phone back the way it was:

    adb shell am broadcast -a com.hajeb.blocker.CLEAR_DEVICE_OWNER -n com.hajeb.blocker/.ConfigReceiver
    adb uninstall com.hajeb.blocker

That command does three things, in this order: unblocks uninstall, gives Private DNS back to
Android's default (Automatic), then clears Device Owner so the app is an ordinary app again.
Check the result line it prints back. The same three steps by hand:

    adb shell am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver
    # then, once it is no longer device owner:
    adb shell dpm remove-active-admin --user 0 com.hajeb.blocker/.AdminReceiver
    adb uninstall com.hajeb.blocker

A factory reset also removes all of it. Nothing here survives that.

What is and is not affected:

- Removing accounts to qualify for Device Owner: the phone keeps its apps and files. That
  account's own local data leaves the device (contacts, mail cache, Play services state, apps
  signed in with it) and comes back when the account is added again. Some apps will ask you to
  sign in again.
- A factory reset erases everything on the phone.
- Uninstalling the app afterwards leaves your files and other apps alone. What is lost is the
  app's own state: domains added with ADD_DOMAINS and the block counters.
- Uninstall blocking covers this app only. It does not stop you removing or changing anything
  else on the phone.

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
