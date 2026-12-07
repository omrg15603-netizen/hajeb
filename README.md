# Hajeb

An Android adult-content blocker with no UI at all: no launcher icon, no screens. Everything is
set up and controlled from adb. Built on GitHub Actions, debug APK only, no signing key needed.

It has two independent ways to block, and they can be used separately:

1. **Private DNS, enforced through Device Owner.** Android resolves every domain through a
   filtering DNS-over-TLS resolver. Uses **no VPN slot**, so any other VPN still works whenever
   you want it.
2. **Local filter.** A `VpnService` that checks every DNS query against a blocklist on the
   phone. This one holds Android's single VPN slot while it runs, so it has to be stopped before
   another VPN can connect. Nothing pins it, so that is one tap or one adb command.

## Install

    adb install -r hajeb-debug.apk

There is nothing to open. The app has no launcher entry.

## Device Owner (needed for enforcement and uninstall blocking)

Android refuses to hand out Device Owner while any account is on the phone, so this usually
means a factory reset first, then:

    adb shell dpm set-device-owner com.hajeb.blocker/.AdminReceiver

Then:

    # block uninstall: factory reset becomes the only way out
    adb shell am broadcast -a com.hajeb.blocker.BLOCK_UNINSTALL -n com.hajeb.blocker/.ConfigReceiver

    # enforce a filtering resolver over DNS-over-TLS, uses no VPN slot
    adb shell am broadcast -a com.hajeb.blocker.SET_PRIVATE_DNS --es host family.adguard-dns.com -n com.hajeb.blocker/.ConfigReceiver

    # undo it
    adb shell am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver

Free resolvers that filter adult content (all answer DNS-over-TLS on port 853):

| Hostname | Who |
| --- | --- |
| `family.adguard-dns.com` | AdGuard family protection, also blocks ads |
| `family-filter-dns.cleanbrowsing.org` | CleanBrowsing family filter |
| `family.cloudflare-dns.com` | Cloudflare for Families (1.1.1.3) |

For your own blocklist, make a free NextDNS profile, add domains and blocklists there, and use
the hostname NextDNS gives you (`xxxxxx.dns.nextdns.io`). Free tier allows 300k queries a month.

Cost of this mode: DNS goes through that provider and the blocklist is theirs, not something
stored on the phone.

## Local filter (uses the VPN slot while it runs)

    # grant VPN consent once, so nothing has to be tapped on the phone
    adb shell appops set com.hajeb.blocker ACTIVATE_VPN allow

    adb shell am start-foreground-service -n com.hajeb.blocker/.DnsVpnService
    adb shell am stopservice -n com.hajeb.blocker/.DnsVpnService

How it works: the VPN takes only traffic to its own DNS address (`10.111.222.2`), which Android
uses as the system resolver while it is up. Ordinary traffic keeps using the normal network
path and nothing is proxied. Queries are checked against `app/src/main/assets/blocklist.txt`
with suffix matching (`pornhub.com` also covers `www.pornhub.com`); blocked names get NXDOMAIN
straight away, everything else is forwarded to `1.1.1.1` then `9.9.9.9`.

Add domains without rebuilding:

    adb shell am broadcast -a com.hajeb.blocker.ADD_DOMAINS --es domains "one.com,two.com" -n com.hajeb.blocker/.ConfigReceiver

## Status

    adb shell am broadcast -a com.hajeb.blocker.STATUS -n com.hajeb.blocker/.ConfigReceiver

prints one line back through `am broadcast` (filter, rules loaded, queries blocked, last blocked
domain, device owner, uninstall blocked, private DNS state).

## Build

Every push to `main` builds an APK on GitHub Actions and attaches it to a release. Locally:

    gradle :app:assembleDebug

## Limits worth knowing

- DNS filtering works on names. It cannot catch content served from a domain that is not on the
  list, and it does nothing inside apps that use their own encrypted DNS.
- If Private DNS is set to a hostname, that bypasses the local filter's resolver. Use one or the
  other, not both.
- Browsers with DNS-over-HTTPS turned on bypass both.
- The local filter handles UDP DNS only, not TCP. Almost nothing on a phone uses TCP DNS.
- While another VPN is connected the other VPN may override the resolver, so blocking is then
  whatever that VPN does.
- The NSFW screenshot model is not in this build. It is the next phase.
