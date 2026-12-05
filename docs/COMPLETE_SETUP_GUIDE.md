# NW Track API: complete setup guide

This guide is for an administrator setting up NW Track API on a new machine. It covers a fresh Windows installation, factory Wi-Fi access, private access through Tailscale, basic operation, and recovery. A separate Linux section describes the current Linux script and its limitations.

This repository deploys the API and database. The React portal and Android app are separate projects and are not installed by these commands. The proposed licensing module is not yet part of this setup.

## 1. Before starting

Have the following ready:

1. A dedicated machine, administrator access, a stable network connection, and enough disk space for the database and backups. A starting recommendation is 4–8 CPU cores, 16 GB RAM, and a 500 GB SSD.
2. The complete, approved NW Track source release, including `compose.yaml`, `pom.xml`, `src`, `nginx`, and `deployment`. Obtain the repository URL or release package from the NoWash team. Do not copy another factory's `.env` or database for a new installation.
3. A Tailscale account/network and permission from its administrator to add the server and client devices. HTTPS/Serve may need a one-time tailnet administrator approval.
4. A Windows user account that will run Docker Desktop and sign in to Tailscale, plus permission to approve Windows administrator prompts.
5. A backup destination on a different machine, NAS, or external disk, and a secure place to store the administrator password and configuration secrets.

The server must remain powered on, connected to the network, and able to run Docker. A UPS and a reserved LAN IP address are recommended for a factory installation. Do not configure router port forwarding for NW Track.

## 2. Install Windows prerequisites

1. Install a Windows version supported by Docker Desktop. Enable hardware virtualization and WSL 2 as described in [Docker's Windows installation guide](https://docs.docker.com/desktop/setup/install/windows-install/). Restart Windows if requested.
2. Install Docker Desktop from that guide, select the Linux containers/WSL 2 backend, start Docker Desktop, and wait until its engine is running. Docker Desktop includes Docker Compose. Check Docker's commercial licensing terms for your organization.
3. Sign in to the Windows account that will own the installation. Open **PowerShell**, not an elevated session, and verify:

   ```powershell
   docker version
   docker compose version
   ```

   The first command should show both client and server information. If Docker is not running or the commands are not found, finish Docker Desktop setup before continuing.
4. Obtain and extract or clone the approved NW Track source to a permanent folder. Open PowerShell in that folder, for example:

   ```powershell
   Set-Location 'C:\NWTrack\nw-track-api-fresh'
   ```

   Substitute the actual path. Docker builds the application from the source; a separate local JDK or Maven installation is not required for this Docker workflow. The initial build requires internet access to download images and build dependencies.

## 3. Install and sign in to Tailscale

For the most reliable Windows user-session setup, install Tailscale before running the NW Track installer:

1. Download and install the Windows client from [Tailscale's download page](https://tailscale.com/download/windows).
2. In the same Windows account that runs Docker Desktop, open Tailscale, sign in, and connect it to the intended tailnet. Ask the tailnet administrator to approve the device if required.
3. If this server must remain connected when the Windows user signs out, enable **Run unattended** in the Windows Tailscale client, according to your organization's policy. Docker Desktop must also be running for NW Track to work; unattended Tailscale alone does not start Docker Desktop.
4. From the same normal PowerShell window, check:

   ```powershell
   & "$env:ProgramFiles\Tailscale\tailscale.exe" status
   ```

The installer can install Tailscale when missing, including a signed installer fallback if Windows Package Manager fails. Installing and signing in first avoids doing the initial sign-in in the elevated administrator session, which may belong to a different Windows account.

## 4. Start the API and enable Tailscale

From the repository root, in the normal PowerShell window of the Tailscale user, run:

```powershell
.\deployment\windows\install.cmd start -TailscaleEnabled true
```

1. The installer prepares Tailscale in the original user session and requests Windows administrator approval. Approve the prompt.
2. In the administrator window it configures the network/firewall, generates configuration on a new installation, builds and starts the containers, and waits for the API. Read any errors in that window. Close it when instructed so the original window can finish the Tailscale setup.
3. If Tailscale displays a browser link to enable HTTPS/Serve, a tailnet administrator must open it, select the correct tailnet, and approve it. If the command exits before approval completes, rerun the installer.
4. Wait until the original window reports that Tailscale setup is complete and prints the private Swagger URL. Record the hostname and port. Do not copy the hostname from another server: each machine has its own Tailscale name.

On first start, `.env` is generated in the repository root with database credentials, a JWT secret and a bootstrap administrator password. Secure this file; do not commit it or share its contents. The initial administrator username and password are displayed on the first creation. If needed, an authorized administrator can view only the bootstrap fields locally:

```powershell
Select-String -Path .\.env -Pattern '^BOOTSTRAP_ADMIN_USERNAME=', '^BOOTSTRAP_ADMIN_PASSWORD='
```

The bootstrap account is created on an empty database. Changing these values later does not reset an existing account. Sign in and change the initial password using the available account-management flow. Keep an independent protected copy of the deployment secrets; the database backup does not include them.

Tailscale is disabled by default on a new installation; `-TailscaleEnabled true` saves the enabled setting. Subsequent starts can use:

```powershell
.\deployment\windows\install.cmd start
```

To disable private Tailscale access later, run ` .\deployment\windows\install.cmd start -TailscaleEnabled false` from the signed-in Tailscale Windows account. This changes the NW Track Tailscale setup; it does not uninstall Tailscale.

## 5. Verify access on the factory network

The installer prints the server's detected Wi-Fi address. On a phone connected to the same factory Wi-Fi, replace the example IP with that address:

```text
http://192.168.1.10/actuator/health
http://192.168.1.10/swagger-ui.html
```

The health response should contain `"status":"UP"`. The root URL `/` is not a portal page. The default Windows local connection is **HTTP**, so credentials and business data are not encrypted on that connection. For encrypted local traffic, use Tailscale on the device, or arrange the separate factory HTTPS/CA configuration described in the repository README.

Client isolation on guest Wi-Fi, an incorrect subnet, or a changed server IP can prevent local access. Reserve the server address in DHCP where possible; rerun the installer if the network address changes. The automatic Windows network detection is based on Wi-Fi. For an Ethernet-only server, verify the detected interface and configuration before deployment; do not assume the Wi-Fi setup applies unchanged.

## 6. Connect phones and pads using Tailscale

1. Install Tailscale from the device's official app store and open it.
2. Sign in with an account that is a member of the same tailnet and is permitted by its access policy to reach the server. Approve the VPN connection on the device and turn Tailscale on.
3. Using the **private hostname printed by this installation**, open:

   ```text
   https://<server-name>.<tailnet-name>.ts.net:18443/actuator/health
   https://<server-name>.<tailnet-name>.ts.net:18443/swagger-ui/index.html
   ```

4. Confirm health shows `UP`. Repeat on every phone or pad, including one on mobile data if remote access is needed. Test a normal NW Track login and an authorized operation as well: a health response alone does not verify application authentication.
5. Keep Tailscale connected on the client and server. The Tailscale network policy controls which devices can reach the service; NW Track users still need their own login and role permissions.

For the previously verified server only, the health URL was `https://ashwini.taildddbd7.ts.net:18443/actuator/health`. A new server will generally have a different name. The gateway is private Tailscale Serve, not public Funnel; it proxies to `127.0.0.1:18080` on the server. No public source-IP allowlist is needed for this private route.

## 7. Portal and Android integration

The API base URL for Tailscale clients is `https://<server-name>.<tailnet-name>.ts.net:18443`. Configure the separate Android app to use that base and its existing API path, then build and test it with Tailscale connected. Native Android network requests do not use browser CORS, although a WebView may.

The React portal must itself be built and hosted separately. If its browser origin differs from the API origin, add the exact portal origin (scheme, hostname and port, with no path or trailing slash) to `CORS_ALLOWED_ORIGINS` in `.env`; preserve any other required origins. Restart through `install.cmd start`. Browser WebSocket origin settings are separate and must also be reviewed if the portal uses live updates. The portal's exact build, hosting and API URL settings depend on its separate repository and are not configured by this installer.

## 8. Daily operation and backup

Run from the repository root in the Windows account that can access Docker Desktop:

```powershell
.\deployment\windows\install.cmd start
.\deployment\windows\nwtrack.cmd status
.\deployment\windows\nwtrack.cmd logs
.\deployment\windows\nwtrack.cmd stop
.\deployment\windows\install.cmd test
.\deployment\windows\install.cmd backup
```

`logs` follows the output; press Ctrl+C to stop viewing it. `stop` stops the deployment; it is not a database reset. Do not run a reset or delete Docker volumes on a production database unless data deletion is explicitly intended.

The backup command creates a ZIP in `backups\`, or specify a separate destination:

```powershell
.\deployment\windows\install.cmd backup -BackupDirectory 'E:\NWTrack-Backups'
```

Backups are **manual**, not automatically scheduled. Copy completed ZIPs to independent storage, protect them, and regularly rehearse restoring them. The ZIP includes `RESTORE.txt`; detailed instructions and limitations are in [DATABASE_BACKUP.md](DATABASE_BACKUP.md). It excludes `.env`, certificates, application source and images. Choose backup frequency based on acceptable data loss; a daily dump can lose up to a day's changes and does not provide a five-minute recovery point.

Containers use Docker restart policies, but on Windows they depend on Docker Desktop starting and being available. Test the complete machine restart and recovery procedure in your environment rather than assuming the API is available after reboot.

## 9. Troubleshooting

| Symptom | Check |
| --- | --- |
| Docker command unavailable or server connection fails | Start Docker Desktop under the intended Windows user; check `docker version` and WSL 2. |
| Compose fails or API stops | Read the **first actual error** above the final Compose message. Run `deployment\windows\nwtrack.cmd logs`; inspect database and API logs, including Flyway errors. Do not delete volumes to fix startup. See [migration compatibility](MIGRATION_COMPATIBILITY.md) before upgrading an existing database. |
| Tailscale reports `401 Unauthorized` or another Windows user owns it | Run the installer from the Windows account signed in to the Tailscale tray app, leaving its original window open through finalization. Approve UAC when requested. |
| Serve asks for approval | Open the exact URL printed by Tailscale as a tailnet administrator and enable HTTPS/Serve for the correct tailnet, then retry. |
| Health works on one phone but not another | Check that the second phone is connected to the correct tailnet, is allowed by policy, and is opening the exact private HTTPS URL with port `18443`, not the server's Wi-Fi address. |
| Private URL times out on every phone | Check server Tailscale status, Docker/API health, `tailscale serve status`, the VPN gateway container, and the tailnet access policy. The local gateway needs `127.0.0.1:18080`; port `18443` must not conflict with another Serve configuration. |
| Browser reports a CORS error | Add the actual portal origin to the API's CORS settings and restart; verify WebSocket origin settings separately if applicable. |
| Local Wi-Fi times out | Confirm the server IP, subnet/firewall, phone network and absence of Wi-Fi client isolation. Rerun setup after a network change. |

Avoid sharing `.env`, passwords, JWT secrets, private keys or unreviewed logs in support requests.

## 10. Linux server: current deployment and Tailscale status

The Linux installer is separate from the Windows installer. Install Docker Engine and the Compose plugin using [Docker's Ubuntu guide](https://docs.docker.com/engine/install/ubuntu/), plus `openssl`, `curl` and `iproute2`. Obtain the approved source release. From its root:

```bash
chmod +x deployment/linux/nwtrack.sh
sudo deployment/linux/nwtrack.sh install
```

The script generates `.env`, detects the default network interface, configures the factory network, creates an internal CA and HTTPS certificate, starts the containers, and checks health. It uses `nowash-track.com` as its local domain and instructs you to configure router DHCP DNS to the server. The factory CA certificate at `deployment/certificates/ca.crt` must be trusted on clients; protect `ca.key`. The local DNS service must be able to resolve names needed by your network before changing factory-wide DHCP DNS. Coordinate that change with the network administrator. The script may modify UFW rules and the server's CA trust.

Retrieve the generated bootstrap username/password securely from `.env`; never paste the secrets into a ticket. Normal operations include `sudo deployment/linux/nwtrack.sh status`, `logs`, `start`, `restart`, `stop`, and `test`. A `reset --confirm-delete` removes database volumes and data; do not use it for normal recovery.

**Linux Tailscale is not yet integrated into `nwtrack.sh`.** Installing Tailscale for Linux and running `tailscale up` only connects the machine to the tailnet; it does not automatically create the Windows-style VPN gateway, configure Serve, or add the API's Tailscale origins. The Linux script currently selects the `https` Compose profile and does not activate the `vpn` profile. Arrange and test a separate Linux gateway/Serve deployment before promising mobile access. See [Tailscale's Linux instructions](https://tailscale.com/docs/install/linux) and [Serve documentation](https://tailscale.com/docs/features/tailscale-serve). The Windows backup command is likewise not a Linux backup solution; establish and test a Linux PostgreSQL backup and restore procedure before production.

## 11. Acceptance checklist

- [ ] Docker and all required NW Track containers are running and API health is `UP`.
- [ ] Initial administrator can log in and has changed the bootstrap password.
- [ ] Factory local access works from the intended network, with the chosen encryption approach.
- [ ] On Windows, two authorized Tailscale devices can reach the private health URL; an actual app login and operation work.
- [ ] Access is limited by the intended Tailscale policy and NW Track roles.
- [ ] An independent database backup exists and a restore has been tested.
- [ ] The operator knows where configuration secrets are stored and how to restart the service after a power failure.
