# Hajeb

An Android adult-content blocker with no UI at all: no launcher icon, no screens, nothing in the
app drawer. Everything is set up and controlled from adb. Requires Android 12 or newer
(`minSdk 31`).

The APK is signed with a real release key and is attached to each release:
https://github.com/omrg15603-netizen/hajeb/releases/latest

It has two independent ways to block:

1. **Local filter.** A `VpnService` that checks every DNS query against a blocklist on the
   phone. This is the route that works on the phone this was built for (Samsung A06, Android 16,
   One UI 8). It holds Android's single VPN slot while it runs, and one command gives it back.
2. **Private DNS, enforced through Device Owner.** Android resolves every domain through a
   filtering DNS-over-TLS resolver. Uses **no VPN slot**, so another VPN can still be used. On
   the A06 this was tested on, the Dhizuku call answered ok but the phone did not filter through
   it, so treat this route as unproven there and use the local filter instead.

## Install

    adb install -r app-release.apk

There is nothing to open. The app has no launcher entry.

Every command below is a broadcast to `com.hajeb.blocker.ConfigReceiver`, and that receiver
requires `android.permission.DUMP`. Only the shell user (adb, or a terminal app with Shizuku) and
root hold it, so no ordinary app on the phone can reconfigure or disable the filter.

## Local filter (the route that works, uses the VPN slot while it runs)

Install the signed APK from the latest release, then:

    adb install -r app-release.apk
    adb shell appops set com.hajeb.blocker ACTIVATE_VPN allow
    adb shell am broadcast -a com.hajeb.blocker.START -n com.hajeb.blocker/.ConfigReceiver

Undo, in one line:

    adb shell am broadcast -a com.hajeb.blocker.STOP -n com.hajeb.blocker/.ConfigReceiver

If Private DNS is pinned to a hostname, Android sends DNS straight to that resolver and this
filter never sees a query. Clear it first:

    adb shell am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver

How it works: the VPN takes only traffic to its own DNS address (`10.111.222.2`), which Android
uses as the system resolver while it is up. Ordinary traffic keeps using the normal network
path and nothing is proxied. Queries are checked against `app/src/main/assets/blocklist.txt`
with suffix matching (`pornhub.com` also covers `www.pornhub.com`); blocked names get NXDOMAIN
straight away, everything else is forwarded to `1.1.1.1` then `9.9.9.9`. Nothing sets it as an
always-on VPN, so it never locks the VPN slot when it is stopped.

Add domains without rebuilding:

    adb shell am broadcast -a com.hajeb.blocker.ADD_DOMAINS --es domains "one.com,two.com" -n com.hajeb.blocker/.ConfigReceiver

## Privileged route: Dhizuku (uses no VPN slot, not proven on the A06)

This app does not need to be Device Owner itself. Dhizuku holds Device Owner and lends the
privilege to apps that ask. If Dhizuku is not on the phone, the privileged commands answer with
an error and the local filter below still works.

One-time permission grant. The consent dialog belongs to Dhizuku, so this app still needs no
screen of its own:

    adb shell am broadcast -a com.hajeb.blocker.REQUEST_DHIZUKU -n com.hajeb.blocker/.ConfigReceiver

then tap Allow in Dhizuku's dialog. That is the whole grant. (Run it from adb, or from a
terminal app with Shizuku, since there is no UI in this app.)

Then:

    # enforce a filtering resolver over DNS-over-TLS, uses no VPN slot
    adb shell am broadcast -a com.hajeb.blocker.SET_PRIVATE_DNS --es host family.adguard-dns.com -n com.hajeb.blocker/.ConfigReceiver

    # block uninstall
    adb shell am broadcast -a com.hajeb.blocker.BLOCK_UNINSTALL -n com.hajeb.blocker/.ConfigReceiver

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

## Reading the log

Every command result and every blocked domain is logged under one tag:

    adb logcat -s Hajeb

`blocked pornhub.com` means the filter answered a query itself. `VPN consent is missing` means the
ACTIVATE_VPN appop was not granted, and the line names the command that grants it.

## Status

    adb shell am broadcast -a com.hajeb.blocker.STATUS -n com.hajeb.blocker/.ConfigReceiver

prints one line back through `am broadcast`: filter on or off, rules loaded, queries blocked,
last blocked domain, device owner, uninstall blocked, and the Private DNS state. The same line
is written to `/data/data/com.hajeb.blocker/files/last_result.txt`.

## Undo everything (tested route)

Order matters:

    # 1. give Private DNS back to Android's default
    adb shell am broadcast -a com.hajeb.blocker.CLEAR_PRIVATE_DNS -n com.hajeb.blocker/.ConfigReceiver

    # 2. stop the local filter if it is running
    adb shell am broadcast -a com.hajeb.blocker.STOP -n com.hajeb.blocker/.ConfigReceiver

    # 3. unblock the uninstall, if it was blocked
    #    (same command that cleared Private DNS also clears the uninstall block)
    adb shell am broadcast -a com.hajeb.blocker.CLEAR_DEVICE_OWNER -n com.hajeb.blocker/.ConfigReceiver

    # 4. remove the app
    adb uninstall com.hajeb.blocker

If the uninstall is refused, the uninstall block is still on: run step 3 again, or open Dhizuku
and use it, then retry step 4. That refusal is the block doing its job.

To remove Dhizuku itself and give Device Owner up: open Dhizuku, tap Deactivate, confirm. Only
after that can Dhizuku be uninstalled. `dpm remove-active-admin` does not work on a device
owner, and a factory reset also clears it. Deactivating Dhizuku also returns Private DNS to the
phone's own settings, because Dhizuku was the admin that held it.

What is and is not affected:

- Nothing here touches your accounts, files or other apps.
- Uninstalling this app loses only its own state: domains added with ADD_DOMAINS and counters.
- Uninstall blocking covers this app only.
- A factory reset removes all of it.

## Signing

Release APKs are signed with a self-signed release key (`alias hajeb`, RSA 2048, valid 30 years).
Android ties updates to that key: an installed copy can only be updated by an APK signed with
the same key. Lose the key and the only way onto that phone again is uninstall then install.

Where the key lives:

- It is packed as `hajeb.jks` plus `keystore.properties` inside `bundle.tar.gz`, base64-encoded,
  and stored as the repository's encrypted Actions secret `SIGNING_BUNDLE`. The workflow writes
  it to the runner, signs, and never commits it. GitHub does not let anyone read a secret back,
  so the secret is a backup, not the primary copy.
- The primary copy is the same `bundle.tar.gz`, kept in the owner's private Google Drive as
  `hajeb-signing-bundle.tar.gz`. Unpack it and the keystore and its passwords are there.
- `.gitignore` excludes `keystore.properties` and `*.jks`, so neither can be committed by
  accident.

To build locally with signing, unpack the bundle at the repository root (so `hajeb.jks` and
`keystore.properties` sit next to `settings.gradle.kts`) and run the release build. Without
those files `assembleRelease` produces an unsigned APK.

## Build

Every push to `main` builds, signs and publishes an APK on GitHub Actions and attaches it to the
release for the version in `app/build.gradle.kts`.

    gradle :app:assembleRelease

## Limits worth knowing

- 0.2.2 was run on the phone this was built for and the local filter worked: 70 rules loaded,
  `pornhub.com` answered `unknown host`, `wikipedia.org` resolved, blocked counter moved to 1.
  Two earlier bugs were found on that phone and fixed in 0.2.2: the receiver refused every
  command because it compared `Binder.getCallingUid()` against the shell uid (the manifest now
  puts `android.permission.DUMP` on it), and the local filter called `establish()` without
  `VpnService.prepare()` so it never built a tunnel. The Private DNS route was not proven on that
  phone.
- DNS filtering works on names. Content served from a domain that is not on the list gets
  through.
- Do not run both routes at once: Private DNS set to a hostname bypasses the local filter's own
  resolver.
- While the local filter runs, Android shows its foreground-service notification. That is the
  only visible trace.
- The NSFW screenshot model is not in this build. It is the next phase.
