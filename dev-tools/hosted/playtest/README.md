# Playtest server

One server that always runs current `develop`, for playing. It keeps its world, accounts and characters through updates ([ADR 0188](../../../design/architecture/decisions/adr-0188-one-kept-playtest-world-before-v1.md)). The game itself is installed and updated by the [first-walk install tool](../account-bootstrap/first-walk/README.md); this folder holds what surrounds it.

**Not installed anywhere yet.** The tests use real Git, HAProxy, `age` and `tar`, but fake Docker, systemd, OneDrive and install tool. The install tool's `update`, `public`, `backup` and `play --service` commands come in their own pull requests, and this can't run before they are in.

## How it works

1. GitHub: after a `develop` commit's images pass Smoke, [`publish-release.sh`](publish-release.sh) publishes `firemud-playable-release:develop`, which names the exact image digests for that commit.
2. Server: every ten minutes a timer runs [`playtest_server.py tick`](server/playtest_server.py). It takes the daily backup, hands over a renewed certificate and installs a newer release. Each closes the game for some minutes, so each waits until nobody is connected, for at most a day: a connection needs no sign-in, so a stranger could otherwise hold one open for ever.
3. Entrance: [HAProxy](server/haproxy.cfg) is the only way in. It lets through Telnet over TLS on port 32016 and, for browsers, the `/play` page and the few paths that page uses. Registration, password reset, every other API path and everything private are refused.

| What happens during an update | Result |
| --- | --- |
| It works | The new version runs. |
| Something fixable is wrong, such as a missing image | Nothing changed. Tried again in an hour. |
| The new version can't keep the world | The old version keeps running with its backups, and updates wait for a person. |
| The new version doesn't work | The install tool puts the old one back. The next `develop` version is tried. |
| Anything else, or the server restarted in the middle | The game stays closed until a person has looked. |

`https://dev.preview.firedevops.net/server-status/status.json` shows the running commit, the last backup and `state`: `ok`, `update-failed`, `needs-new-world` or `needs-a-person`. After dealing with the cause, run `playtest_server.py retry` as root, then `systemctl start firemud-playtest`.

## Who can do what

- The game runs as `firemud` with Docker access, which is as powerful as root on this server. Nothing else may run as that user. **The GitHub runner used to: move it to its own user first.**
- Each version's checkout belongs to root, so the game can't change the code that runs next. A release is accepted only if its commit is on `develop` and newer than the installed one.
- Only the accounts that the install tool made can sign in.
- Kubernetes hides browser visitors' addresses on this server, so the limit on sign-ins (60 a minute) counts all browsers together. Someone hammering it can keep others from signing in on the page, but not on Telnet, where limits count per address.

**Before anyone but the owner gets an account**, two things in the game need fixing:

- The page's sign-in (`player-bootstrap`) has no limit on wrong passwords of its own and answers faster for an unknown name. The install tool's accounts have long random passwords, so this doesn't let anyone in today. It would matter for passwords that people choose.
- TCP Proxy sees every Telnet player as this server, and Account counts wrong passwords in fixed 15-minute windows. Twenty from anyone stop all Telnet sign-ins until the window ends, and five on one name stop that name; the install tool's names are in this repository. A stranger can't get in this way, but can keep Telnet sign-ins closed for as long as they keep trying. The page still works then, and people already playing aren't affected.

## Backups

One a day, encrypted for a key that this server doesn't have, in its own OneDrive folder. The newest 14 stay there and the newest one also stays on the server. A backup contains the game's private keys and passwords. It can be put back only into the same cluster, with the version named in its `playtest-release.json`.

```bash
age --decrypt --identity backup-key.txt firemud-playtest-<time>.tar.age | tar --extract --zstd
```

Then stop `firemud-playtest` and use the install tool's `restore`.

## Install

As root, on Ubuntu 24.04 with Docker and k3s. Do the last step only after the security review.

1. Move the GitHub runner to its own user. Check with `ps -u firemud` that nothing of `firemud` is left except containers that happen to share its number.
2. Install `haproxy age zstd rclone git python3-grpcio python3-cryptography python3-yaml python3-websocket`, then `kubectl` and the pinned `kind` in `/usr/local/bin`. Set `fs.inotify.max_user_instances=1024` in `/etc/sysctl.d/90-firemud-playtest.conf` and load it. Stop HAProxy for now.
3. Create the folders and the source:

   ```bash
   root=/var/lib/firemud-playtest
   install -d -m 755 $root $root/releases $root/public /opt/firemud-playtest /etc/firemud-playtest
   install -d -m 711 $root/backups
   install -d -m 700 -o firemud -g firemud $root/world $root/home
   git clone --bare https://github.com/benhook1013/FireMUD.git $root/source.git
   ```

4. Copy `playtest_server.py` to `/opt/firemud-playtest`, the units to `/etc/systemd/system` and `haproxy.cfg` to `/etc/haproxy`. They are copies on purpose: an update of the game never changes them.
5. Put a read-only registry login in `/etc/firemud-playtest/docker/config.json`, the OneDrive login in `/etc/firemud-playtest/rclone.conf` (both mode 600), and this in `/etc/firemud-playtest/server.json`:

   ```json
   {"root": "/var/lib/firemud-playtest", "uid": 1000, "gid": 1000, "dockerGid": 0, "python": "/usr/bin/python3",
    "origin": "https://dev.preview.firedevops.net", "certificateSecret": "firemud-playtest/playtest-tls",
    "backupRecipient": "age1...", "backupRemote": "onedrive:FireMUD playtest backups"}
   ```

   `dockerGid` is the number from `getent group docker`. Make the backup key with `age-keygen` on another computer and keep it in two places.
6. Run `playtest_server.py prepare` with the two variables from `firemud-playtest-tick.service`. It prints the release's folder. As `firemud`, install the game from its `checkout` with that `release.json`, the creator terms and the folder `/var/lib/firemud-playtest/world`.
7. Run `playtest_server.py adopt <commit>`, then `systemctl enable --now firemud-playtest firemud-playtest-web`. Sign in and walk through an SSH tunnel.
8. Check that `sshd -T` shows `passwordauthentication no`, and from another machine that only ports 22, 80, 443 and 32016 answer.
9. **Opens it to the internet:** `kubectl apply -f front.yaml`, wait for the certificate, start HAProxy, then `systemctl enable --now firemud-playtest-tick.timer`. The first run hands the certificate to the game.
