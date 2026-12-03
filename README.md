# Morpheus Guest OS Updates Plugin

Patch compliance and OS update management for Linux and Windows guests in Morpheus.

- **Compliance at a glance** – dashboard with compliance %, servers with pending / security updates, restart-required and failed installs. Filter, sort and export to CSV.
- **Insights charts** – compliance trend over 30 days to 1 year (all servers or one update group), servers with pending security updates over time, compliance breakdowns by OS, update group and cloud, and a histogram of pending security updates per server. Hover for values, click a breakdown row to jump to those servers, or switch any trend to a table.
- **Compliance report** – *Guest OS Patch Compliance* under Operations › Reports, with filters for OS, update group and "only servers needing attention", optional list of pending security updates per server. Schedule and export it like any Morpheus report.
- **Linux and Windows** – `apt` (Ubuntu/Debian), `dnf` / `yum` (RHEL, Rocky, Alma, Oracle, Amazon Linux, Fedora, CentOS) and `zypper` (SLES/openSUSE); Windows Update Agent (honours WSUS / WUfB configuration).
- **Agent first, SSH / WinRM fallback** – commands run through the Morpheus agent when it is installed. If the agent is missing or does not respond, the same command is retried over SSH (Linux) or WinRM (Windows) using the server's stored credentials (or override credentials from the plugin settings). The transport used is shown per server.
- **One-click installs** – install all updates, security updates only, or hand-picked packages / KBs, with a restart policy (never / if required / always) and exclusions (`kernel*`, `docker-ce`, `KB5034441`, …).
- **Failure reporting** – every install records outcome (succeeded / partially failed / failed), the failing packages or KBs with their HRESULT, error lines and the tail of the package manager log. Failures also raise a Morpheus alarm on the server.
- **Scheduled checks** – a global check interval (default 24 h) with per-group overrides.
- **Label-based update groups** – build a group from Morpheus labels instead of (or as well as) picking servers. Every server whose instance, or the server itself, has the labels is in the group, including instances labelled later. The group card lists the servers it currently contains.
- **Update groups with maintenance windows** – put servers in a group and give it a schedule: weekly (e.g. every Sunday 02:00) or monthly (e.g. *second Tuesday + 3 days* at 02:00 America/New_York), a window length, rolling batch size and "halt on failure".

## Where it shows up in Morpheus

| Location | What you get |
|---|---|
| **Operations › OS Updates** | The full dashboard (Servers, Insights, Update Groups, History) inside the normal Morpheus page. Shown to every user whose role has the **Guest OS Updates** permission, in every tenant; each tenant only sees its own servers, groups and history. No access to Integrations is needed. |
| **Administration › Integrations › + Add › Guest OS Updates** | Optional. The same dashboard on an integration page, for administrators who prefer it there. |
| **Infrastructure › Compute › (host / VM) › OS Updates tab** | Pending updates for that server, install / check buttons, last install details and history. |
| **Provisioning › Instances › (instance) › OS Updates tab** | The servers behind the instance with their compliance and actions. |
| **Operations › Reports › Guest OS Patch Compliance** | Point-in-time compliance report for the tenant: totals, breakdown charts and a row per server. |
| `https://<appliance>/plugin/guest-os-updates/dashboard` | Standalone dashboard page (read-only is guaranteed; actions depend on your appliance's CSRF handling for plugin routes – use the integration page for actions). |

## Requirements

- Morpheus **8.1.x or later, including 9.0** (all editions). The plugin is built against Plugin API `1.3.3`, the lowest API shipped with 9.0; newer appliances (API 1.4.x / 1.5.x) load it unchanged. Change `morpheusApiVersion` in `gradle.properties` only if you need a newer API feature.
- Servers must be **managed** by Morpheus (provisioned by Morpheus, or discovered and converted to managed).
- **Linux**: `bash`, `base64` (coreutils). The connection user must be root or have **passwordless sudo** (`sudo -n`). The Morpheus agent already runs as root.
- **Windows**: Windows Server 2012 R2 / Windows 8.1 or later (PowerShell 4+). The WinRM user must be a local administrator. Installs run as `SYSTEM` from a one-off scheduled task (the Windows Update Agent refuses to install over remote WinRM sessions), so they also work over WinRM.

## Build

```bash
./gradlew clean shadowJar        # Windows: gradlew.bat clean shadowJar
```

The plugin is `build/libs/guest-os-updates-<version>.jar` (ignore the `-plain` jar). Pass `-PpluginVersion=1.2.3` to set the version.

Run the unit tests with `./gradlew test`.

## Releases

GitHub Actions (`.github/workflows/build.yml`) builds and tests every push to `main` and every pull request, and keeps the jar as a workflow artifact.

To publish a version, push a tag:

```bash
git tag v1.0.0
git push origin v1.0.0
```

The tag's version (without the `v`) is stamped into the jar and its manifest, and the workflow creates a GitHub Release with generated release notes and one asset named after the repository and tag: `morpheus-guest-os-updates-plugin-v1.0.0.zip`, which contains the plugin jar `morpheus-guest-os-updates-plugin-v1.0.0.jar`. Unzip it and upload the jar to Morpheus.

## Install

1. **Administration › Integrations › Plugins › Add**, upload the plugin jar (`morpheus-guest-os-updates-plugin-<tag>.jar` from the GitHub Release zip, or `guest-os-updates-<version>.jar` from `build/libs`).
2. **Administration › Roles › (role) › Permissions**: set **Guest OS Updates** to **Read** (view only) or **Full** (check, install, manage groups). Every API call checks this permission, including for administrators.
3. (Optional) **Plugins › Guest OS Updates › Settings** – see below.
4. Open **Operations › OS Updates**. The first automatic checks start about 90 seconds after the plugin loads.

### The Operations menu link

Morpheus has no plugin API for main-menu items, so the plugin adds **OS Updates** to the Operations menu itself: a small script, rendered on each page only for users with the Guest OS Updates permission, inserts the link next to **Reports** (in the Operations bar and in the Operations hover menu). The link opens the Operations landing page with `#guest-os-updates`, and the dashboard replaces that page's content.

- **Who sees it:** users whose role has Guest OS Updates set to **Read** or **Full**, in any tenant. Read users can view; Full users can also check, install and manage update groups. To give a tenant's users access, set the permission on the tenant's roles (tenant roles can only grant what the master tenant allows).
- **Users without Operations access:** the link sits in the Operations menu, so a user who cannot see Operations will not see it. They can still use `https://<appliance>/plugin/guest-os-updates/dashboard`.
- **If a Morpheus upgrade changes the menu**, the link may stop appearing; nothing else is affected and the dashboard stays reachable at the URL above (and on the integration page).
- **To turn the link off**, untick **Show In Operations Menu** in the plugin settings. It disappears on the next page load (settings are cached for up to a minute).

## Settings

| Setting | Default | Notes |
|---|---|---|
| Show In Operations Menu | on | Adds **Operations › OS Updates** for users with the Guest OS Updates permission. |
| Default Check Interval (hours) | 24 | 0 disables automatic checks. Groups can override. |
| Only Check Servers In Update Groups | off | Skip automatic checks for servers outside any group. |
| Compliance Counts Security Updates Only | off | Otherwise any pending update makes a server non-compliant. |
| Stale After (hours) | 72 | Last good check older than this shows as *Stale*. |
| Max Parallel Operations | 10 | Appliance-wide concurrency for checks and installs. |
| Use Morpheus Agent When Available | on | |
| Fall Back To SSH / WinRM | on | |
| Command Timeout (seconds) | 120 | Per remote command (launch / status poll). |
| Check / Install / Reboot Timeout (minutes) | 30 / 180 / 20 | |
| Raise Alarms On Failure | on | Alarm after failed installs, or two failed checks in a row. |
| History Entries To Keep | 500 | Per tenant. |
| Fallback SSH / WinRM credentials | blank | Only used for fallback connections; blank = the server's stored credentials. |

## Update groups and labels

A group's servers come from two places, and you can use either or both:

- **Morpheus labels** – type one or more labels and choose *Any of these labels* or *All of these labels*. A server matches when its instance has the labels (Provisioning › Instances › Labels) or the server itself does (Infrastructure › Compute). Matching ignores upper/lower case and is re-evaluated whenever the dashboard loads, a check is due or a maintenance window opens, so newly labelled instances join automatically and unlabelled ones drop out. While editing, the dialog previews which servers match right now.
- **Servers picked manually** – tick servers in the list.

A server belongs to one group at a time. A manual pick always wins (picking a server moves it out of any other group). A server matched only by labels goes to the **oldest** group whose labels match; other matching groups show it as "already belongs to another group".

The group card shows every server currently in the group, whether it came in by label or manually, and its compliance. The Servers tab, CSV export, Insights and the compliance report all use the same membership. Labels are read from Morpheus at most once a minute per tenant.

## How it works

```
Morpheus appliance                                    Guest
──────────────────                                    ─────
Scheduler (1/min, distributed lock for HA)
  ├─ opens due group maintenance windows ─┐
  └─ queues due checks                    │
                                          ▼
UpdateEngine ── launch job ──► agent ──(fails)──► SSH / WinRM
     │                                                 │
     │                     Linux: nohup bash job (root)│ Windows: SYSTEM scheduled task
     │                     /var/lib/guest-os-updates/jobs/<id>.json   C:\ProgramData\GuestOsUpdates\jobs\<id>.json
     └─ poll every 10–30 s ◄───────────── JSON result ─┘
        ├─ restart? wait until the boot id changes, then re-check
        └─ store status / history (Morpheus reference data), raise or clear alarm
```

- Jobs run **detached** on the guest, so long installs and restarts do not depend on the remote session staying open, and status polling can switch between agent and SSH/WinRM.
- Every install does a fresh check before (if the last one is older than 6 h) and after, so the history lists exactly what was installed and what is still pending.
- A server belongs to at most one update group. Scheduled runs skip powered-off servers and stop starting new servers when the window closes.
- Every hour the scheduler refreshes today's compliance snapshot for each tenant; the trend chart shows one point per day (UTC), kept for 400 days. The trend starts on the day the plugin is installed.
- State is stored as Morpheus reference data (categories `guest-os-updates.group`, `.status`, `.history`, `.snapshot`), scoped per tenant. Job files on guests older than 14 days are removed automatically.

## Project layout

```
src/main/groovy/com/guestosupdates/
  GuestOsUpdatesPlugin.groovy     plugin entry point, providers, permission
  PluginSettings.groovy           global settings
  engine/UpdateEngine.groovy      check / install orchestration, rolling runs, restarts
  engine/ServerDirectory.groovy   which servers are eligible
  engine/AlarmService.groovy      Morpheus alarms
  engine/ComplianceView.groovy    compliance rows, totals and breakdowns (dashboard, report, snapshots)
  engine/SnapshotService.groovy   daily compliance snapshots for the trend
  exec/RemoteExecutor.groovy      agent → SSH/WinRM fallback
  exec/ScriptLibrary.groovy       guest job packaging, launch / poll commands
  exec/ResultParser.groovy        output parsing, compliance rules
  schedule/ScheduleCalculator.groovy  maintenance-window maths
  schedule/UpdateScheduler.groovy     minute tick
  store/UpdateStore.groovy        persistence
  ui/                             controller (JSON API), tabs, Operations menu link, integration page, compliance report
src/main/resources/
  scripts/linux/*.sh, scripts/windows/*.ps1   guest-side jobs
  ui/gou-app.js, ui/gou-app.css               browser app (no external assets)
  ui/gou-nav.js                               Operations menu link
  renderer/hbs/*.hbs                          templates
```

## JSON API

All routes are under `/plugin/guest-os-updates/api/` and use the session of the signed-in user.

| Method | Route | Permission | Body / params |
|---|---|---|---|
| GET | `summary` | Read | `serverIds` (optional) |
| GET | `server` | Read | `serverId` |
| GET | `history`, `run` | Read | `max`, `serverId`, `groupId` / `runId` |
| GET | `trends` | Read | `days` (7–400, default 90) |
| GET | `servers` | Read | – |
| POST | `scan` | Full | `serverIds` |
| POST | `apply` | Full | `serverIds`, `securityOnly`, `reboot`, `excludes`, `packages`, `batchSize`, `haltOnFailure` |
| POST | `groups/save`, `groups/delete`, `groups/run`, `groups/scan` | Full | `group` / `groupId` |

POST bodies are form-encoded with a JSON `payload` field.

## Troubleshooting

- **"Could not reach the server"** – the agent did not answer and the SSH/WinRM fallback failed; the message lists each attempt. Check agent status, stored credentials, and that SSH (22) / WinRM (5985/5986) is reachable from the appliance.
- **`sudo: a password is required`** – give the SSH user passwordless sudo, or install the Morpheus agent.
- **Windows `schtasks /Create: Access is denied`** – the WinRM user is not a local administrator.
- Guest-side logs: Linux `/var/lib/guest-os-updates/jobs/<id>.log`, Windows `C:\ProgramData\GuestOsUpdates\jobs\<id>.log`.
- Appliance log: search `Guest OS Updates` in `/var/log/morpheus/morpheus-ui/current`.
- **No OS Updates link under Operations** – check that the user's role has the Guest OS Updates permission and that *Show In Operations Menu* is ticked, then reload the page. In the browser console, `[guest-os-updates] menu link not added` means the Morpheus menu markup changed; use `/plugin/guest-os-updates/dashboard` meanwhile.