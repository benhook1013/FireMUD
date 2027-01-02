# Playtest server

One server follows `develop` for playtesting. It keeps its world, accounts and characters through updates ([ADR 0188](../../../design/architecture/decisions/adr-0188-one-kept-playtest-world-before-v1.md)). The game itself is installed and updated by the [first-walk install tool](../account-bootstrap/first-walk/README.md); this folder holds what surrounds it.

**Not installed anywhere yet.** The tests use real Git, HAProxy, `age` and `tar`, but fake Docker, systemd, OneDrive and install tool. In a trial on a cloud machine this HAProxy configuration let players in to a real installation, over Telnet and in the browser. The updater itself hasn't run with the real install tool yet. The install tool's `update`, `public`, `backup` and `play --service` commands and TCP Proxy's PROXY listener come in their own pull requests, and this can't run before they are in.

## How it works

1. GitHub: after a `develop` commit's images pass Smoke, [`publish-release.sh`](publish-release.sh) publishes a release that names the exact image digests for that commit. The workflow signs it and then makes it the current one, `firemud-playable-release:develop`.
2. Every ten minutes a timer runs [`playtest_server.py tick`](server/playtest_server.py). It takes the daily backup and installs a new release record, including a rebuild of the same commit when its image digests change. Both close the game for some minutes, so both wait until nobody is connected, for at most a day. A stop ordinarily ends that wait. A daily backup does not restart the deadline of an update that was already waiting. The timer also gives HAProxy a renewed certificate, which disturbs nobody and goes on while updates wait for a person.
3. Entrance: [HAProxy](server/haproxy.cfg) is the only way in, and ends the TLS. Players reach it directly, not through k3s, so it sees their addresses and limits each one. It passes a Telnet player's address on to TCP Proxy, which believes it only with the client certificate that the install tool keeps in `telnet-edge` in the installation's folder. The game's internal certificates all last a year from `install`, and nothing renews them yet. The timer's service fails with a message during their last 60 days.
   - Telnet, port 32016: it passes the player's address on to TCP Proxy's [PROXY listener](../../../design/architecture/microservices/tcp-proxy-service/configuration.md) ([ADR 0033](../../../design/architecture/decisions/adr-0033-public-player-facing-telnet-requires-tls.md), edge mode).
   - Browsers, `https://dev.preview.firedevops.net:8443/play`: it lets in only that page and the few paths it uses. Registration, password reset, every other API path and everything private are refused.

| What happens during an update | Result |
| --- | --- |
| It works | The new version runs. |
| Something fixable is wrong, such as a missing image | Nothing changed. Tried again in an hour. |
| The new version can't keep the world | The old version keeps running with its backups, and updates wait for a person. |
| The new version doesn't work | The install tool puts the old one back. The next `develop` version is tried. |
| The login store (Coordination Redis) has lost data | The game stays closed until a person has [restored a backup](#backups). |
| Anything else, or the server restarted in the middle | The game stays closed until a person has looked. |

`https://dev.preview.firedevops.net:8443/server-status/status.json` shows the running commit, the last backup and `state`: `ok`, `starting`, `update-failed`, `needs-new-world`, `needs-restore` or `needs-a-person`. After dealing with the cause, run `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py retry` as root. It also starts the game, which takes a few minutes.

`needs-new-world` means the updater refused a release and kept the installed version running. It never resets the world. For a kept world, the usual fix is a release that preserves migration history and [converts the data once](../../../design/architecture/decisions/adr-0185-no-data-carry-over-before-v1.md#decision) during the update. Run `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py retry` when that release is available. [Start a new world](#start-a-new-world) only as a fallback with the owner's agreement.

`needs-restore` means that Coordination Redis is empty or older than PostgreSQL, so nobody can play. The install tool also notices this when the game starts and before a backup. systemd then leaves the game stopped and the timer's service fails at each run. No new backup is made and no old one is deleted, here or in OneDrive. Restore the last good one.

If browsers are refused for more than a minute while Telnet works, run `systemctl restart firemud-playtest`. That registers the game again, which lets browsers back in. It closes the game for a few minutes.

## Who can do what

- The game's service runs as `firemud` with Docker access, which is as powerful as root on this server. It only starts the node and forwards ports; the game itself runs in containers without extra rights. Nothing else may run as that user. **The GitHub runner used to: move it to its own user first**, without `sudo`, Docker or k3s admin access, or a build could still read the game's keys.
- A release is accepted only if the publishing workflow on `develop` signed it, its commit is on `develop` and is the installed commit or a descendant of it, and each image says it was built from that commit. A same-commit release with different image digests is a new release record and follows the same update checks; an unchanged release record does not trigger an update. Each version's checkout belongs to root, which stops accidents and ordinary writes. It isn't protection against the game's own user, whose Docker access can change anything on this server.
- Only the accounts that the install tool made can sign in.

**Before it opens to the internet**, every finding of the security reviews has to be settled, including limits on wrong passwords in Account itself for both Telnet and the page ([ADR 0034](../../../design/architecture/decisions/adr-0034-layered-abuse-controls-without-attacker-triggered-account-locks.md)). The limits in `haproxy.cfg` count connections and requests and don't replace them.

When retiring a release, the timer removes only its own Docker tags whose image IDs still match the release digests or the backing image IDs recorded at installation. It keeps the installed and waiting releases, including the local images the installer needs to check a restore.

## Run the install tool by hand

In a root shell, define this function for installation, public setup and restore. It runs each command as the game's user and tells Git to trust just the root-owned checkout for that release. Give absolute paths that `firemud` can read. The timer and game service set the same Git exception for their own processes.

```bash
run_first_walk() (
    set -eu
    root=/var/lib/firemud-playtest
    checkout=$(realpath -e "$1/checkout")
    shift
    cd "$checkout"
    umask 077
    sudo -u firemud env HOME="$root/home" PYTHONDONTWRITEBYTECODE=1 GIT_OPTIONAL_LOCKS=0 \
        GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0="$checkout" \
        /opt/firemud-playtest/python/bin/python dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py \
        "$@" --folder "$root/world"
)
```

## Backups

One a day, encrypted for a key that this server doesn't have and signed with one that only this server has. The newest 14 stay in their own OneDrive folder and the newest 7 on the server, also while OneDrive can't be reached. Whatever is still waiting is uploaded at the next run that can reach it, also while updates wait for a person or no new backup can be made. A backup contains the game's private keys and passwords. It can be put back only into the same cluster. The installed version can be newer than the one in the backup's `release.json` only if the added migrations pass the [update and restore checks](../account-bootstrap/first-walk/README.md#update).

When an upload finishes while the game is stopped, old remote backups stay until a later successful timer run confirms that the service is active. Only complete pairs of backups and signatures count toward the limit.

**These backups undo damage to the world. They don't replace a lost server:** the world is tied to its exact cluster, so without the cluster or `/var/lib/firemud-playtest/world` no backup can bring it back. Only a copy of the whole disk would cover that, and this server has none.

**Check the signature first.** Anyone who can write to that OneDrive folder could put a backup of their own there, and a restore would trust it. Go on only if this says `Good "firemud-backup" signature` and the folder in the backup has the same time as the file's name:

```bash
backup=firemud-playtest-<time>.tar.age
ssh-keygen -Y verify -f backup-signers.txt -I firemud-playtest -n firemud-backup -s $backup.sig < $backup &&
  age --decrypt --identity backup-key.txt $backup | tar --extract --zstd
```

Decrypt it only in a folder with mode 700, and delete the result after the restore. If a backup is cut off, the next run of the timer removes its unencrypted copy, also after a restart of the server.

To restore, first keep the timer from opening the game in the middle. Disabling both units also keeps the game closed if the server restarts:

```bash
systemctl disable --now firemud-playtest-tick.timer
flock /var/lib/firemud-playtest/lock true   # Waits for a run that is still busy.
systemctl disable --now firemud-playtest
```

Confirm the game's entrance is closed, all player connections have ended and no new sign-in or connection token can be issued before starting the wait. Keep player access closed for at least one hour before restoring. The application services may still be running without player access during the wait; the restore tool stops all services before replacing the stored data. If any Account sign-in or connection token that could still be outstanding was issued with a longer configured lifetime, wait for that full lifetime instead. Check the applicable configuration, including any earlier longer-lived tokens; if you cannot establish the maximum or confirm access is closed, keep the game closed. This ensures that restored and discarded sign-ins have expired and players must sign in again.

Use [the manual command](#run-the-install-tool-by-hand) with the extracted backup directory in `backup_dir` and a new private directory in `save_dir` where `firemud` can first save the present world.

```bash
run_first_walk /var/lib/firemud-playtest/current restore --from "$backup_dir" --to "$save_dir"
```

Only if the present world can be lost for good, replace `--to "$save_dir"` with `--discard-current`. If a restore was cut off, follow [the recovery instructions](../account-bootstrap/first-walk/README.md#backup). Accounts also go back to how they were. Repeat every block and password change made since the backup before you open the game. Before reopening, follow the applicable [canonical restore-quarantine requirements](../../../design/architecture/system-architecture-backup-recovery.md#restore-mode-selection). Keep the game closed whenever any required evidence is missing or ambiguous. Only when the applicable recovery requirements are satisfied, run `systemctl enable firemud-playtest`, `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py retry`, which starts the game, and `systemctl enable --now firemud-playtest-tick.timer`.

## Start a new world

This deletes the world, its accounts and its characters for good, and its backups can't be put back into the new one. Do it only when the owner has agreed.

1. Close the game with the three commands under [Backups](#backups).
2. Complete the independent [ADR 0185 reset-safety checks](../../../design/architecture/decisions/adr-0185-no-data-carry-over-before-v1.md#decision). Stop if any required outcome is unresolved or uncertain. Only after the owner's agreement and those checks pass, delete the cluster as `firemud`, with the command from the [install tool's guide](../account-bootstrap/first-walk/README.md#when-a-step-was-cut-off), and move `/var/lib/firemud-playtest/world` aside. Create it again as in step 3 below.
3. Install the new version with step 6 below. Then run `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py adopt <commit>`, `systemctl enable firemud-playtest`, `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py retry` and `systemctl enable --now firemud-playtest-tick.timer`. After a change of release, `retry` starts the game and restarts the page on that same release.
4. Once players can get in and a new backup has arrived, delete the folder that you moved aside. It holds the old world's keys.

## Install

As root, on Ubuntu 24.04 with Docker and k3s. The k3s cluster also needs cert-manager and a ready `letsencrypt-prod` ClusterIssuer for the entrance certificate; confirm both prerequisites before installing. Do the last step only once every finding of the security reviews is settled.

1. Move the GitHub runner to its own new user. Check with `ps -u firemud` that nothing of `firemud` is left except containers that happen to share its number. Check with `id` and `sudo -l -U` that the new user has no `sudo` or `docker`, and that it can't read `/etc/rancher/k3s/k3s.yaml` or use `k3s kubectl`.
2. Install `haproxy nftables age zstd rclone git python3-venv`, then GitHub's own current `gh` package (the signature check was tried with 2.89), and `kubectl` and the pinned `kind` in `/usr/local/bin`. Set `fs.inotify.max_user_instances=1024` in `/etc/sysctl.d/90-firemud-playtest.conf` and load it. Run `systemctl disable --now haproxy` for now.
3. Create the folders and the source:

   ```bash
   umask 022
   root=/var/lib/firemud-playtest
   install -d -m 755 $root $root/releases $root/public /opt/firemud-playtest /etc/firemud-playtest
   install -d -m 750 -o root -g firemud $root/backups
   install -d -m 700 -o firemud -g firemud $root/world $root/home
   python3 -m venv /opt/firemud-playtest/python   # Ubuntu's own cryptography is too old for the install tool.
   git clone --bare https://github.com/benhook1013/FireMUD.git $root/source.git
   git --git-dir=$root/source.git show develop:dev-tools/hosted/playtest/server/requirements.txt > /etc/firemud-playtest/requirements.txt
   /opt/firemud-playtest/python/bin/pip install --require-hashes --only-binary=:all: -r /etc/firemud-playtest/requirements.txt
   find $root/source.git ! -user root -o -perm /022   # Has to print nothing.
   ```

   Only root can create backup folders. The installer group needs to open the parent directory for reading to sync a finished backup. Each unencrypted backup directory belongs to `firemud` with mode 700.

4. Copy `playtest_server.py` to `/opt/firemud-playtest`, the units to `/etc/systemd/system` and `haproxy.cfg` to `/etc/haproxy`. They are copies on purpose: an update of the game never changes them. Copy `firemud-playtest.nft` to `/etc/firemud-playtest/firewall.nft` and run `systemctl enable --now firemud-playtest-firewall`. It keeps the entrance closed from outside until step 9, and other users of this server away from the game's own ports.
5. Put a read-only registry login in `/etc/firemud-playtest/docker/config.json`, `GH_TOKEN=` with a GitHub token that has no permissions in `/etc/firemud-playtest/github.env`, the OneDrive login in `/etc/firemud-playtest/rclone.conf` (all mode 600), and this in `/etc/firemud-playtest/server.json`:

   ```json
   {"root": "/var/lib/firemud-playtest", "uid": 1000, "gid": 1000, "dockerGid": 0, "python": "/opt/firemud-playtest/python/bin/python",
    "certificateSecret": "firemud-playtest/playtest-tls",
    "backupRecipient": "age1...", "backupSigningKey": "/etc/firemud-playtest/backup-signing-key",
    "backupRemote": "onedrive:FireMUD playtest backups"}
   ```

   The example `uid` and `gid` are placeholders; use the installed `firemud` account's actual values from `id -u firemud` and `id -g firemud`. `dockerGid` is the number from `getent group docker`. Make the backup key with `age-keygen` on another computer, protect it with a passphrase (`age --passphrase`) and keep it in two places, never on this server or in OneDrive. Then make the key that signs the backups, and keep the line that this prints beside the backup key, as `backup-signers.txt`:

   ```bash
   ssh-keygen -t ed25519 -N "" -C "" -f /etc/firemud-playtest/backup-signing-key
   echo "firemud-playtest $(cat /etc/firemud-playtest/backup-signing-key.pub)"
   ```

6. Install the game:
   - Run `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py prepare` with the variables from `firemud-playtest-tick.service`. It prints the release's folder.
   - **Check that this version holds** [PR 3662](https://github.com/benhook1013/FireMUD/pull/3662) (limits at the entrance), [PR 3664](https://github.com/benhook1013/FireMUD/pull/3664) and [PR 3665](https://github.com/benhook1013/FireMUD/pull/3665) (`update`, `play --service`, `public`, `backup`, `restore`), [PR 3666](https://github.com/benhook1013/FireMUD/pull/3666) and [PR 3667](https://github.com/benhook1013/FireMUD/pull/3667) (worlds from a content file). A world published before 3667 can't go on with it. 3666 raises the number of times a world can be entered in its life from 4,096 to 10,000, which is fixed when the world is created.
   - **Before installing the kept world**, check that the release includes all [publication migrations](../account-bootstrap/first-walk/README.md#update), including the item header even for a world without items. An older trial world cannot take that update. It stays open on the installed version and the status says `needs-new-world`. Only [start a new world](#start-a-new-world) with the owner's agreement.
   - Give the server its own read-only deploy key for the private FireMUD-games repository and clone it as `firemud` into `/var/lib/firemud-playtest/home`. Its text must never get into this repository, an image or a package.
   - Ask the owner for the two character names first. They stay for good and other players see and type them. Set `release` to the folder that `prepare` printed, `terms` and `document` to the creator terms JSON and text files, `content` to the world content file, and `first` and `second` to those names. Use [the manual command](#run-the-install-tool-by-hand) and the pinned Kind executable from step 2. The public setup also switches on the PROXY listener.

     ```bash
     run_first_walk "$release" install --kind /usr/local/bin/kind-0.33.0 --release "$release/release.json" \
         --creator-terms "$terms" --creator-terms-document "$document" \
         --world-content "$content" --characters "$first" "$second"
     ```

     The first install presents the creator terms and stops. The operator must read and personally agree to the terms before repeating the installation with the documented `--accept-creator-terms` option. Do not continue until the installation has completed successfully and all existing public-opening conditions have been met.

     ```bash
     run_first_walk "$release" public --origin https://dev.preview.firedevops.net:8443
     ```

7. Run `/usr/bin/python3 /opt/firemud-playtest/playtest_server.py adopt <commit>`, then `systemctl enable --now firemud-playtest firemud-playtest-web`.
8. Try the entrance while it is closed: `k3s kubectl apply -f "$release/checkout/dev-tools/hosted/playtest/server/certificate.yaml"`, wait for the certificate, then `systemctl enable --now firemud-playtest-tick.timer`. When its first run has written `/var/lib/firemud-playtest/entrance.pem`, run `systemctl enable --now haproxy`. Forward ports 8443 and 32016 through SSH, point `dev.preview.firedevops.net` at `127.0.0.1` in your own `hosts` file, and play in the browser and over Telnet. Then check:
   - `sshd -T` shows `passwordauthentication no`.
   - Gateway's allowed origins hold only the public one.
   - From another machine only ports 22, 80 and 443 answer.
   - The firewall refuses this server's own k3s to Docker: from the game's node, `curl -k https://<this server's address>:6443` gets no answer, and FireController still works.
   - A backup can be restored.
9. **Opens it to the internet:** delete the marked line from `/etc/firemud-playtest/firewall.nft` and run `systemctl reload firemud-playtest-firewall`. Ports 8443 and 32016 should now be the only new ones that answer. Undo the line in your `hosts` file.
