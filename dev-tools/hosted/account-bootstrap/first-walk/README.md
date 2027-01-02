# First-walk install tool

Installs FireMUD's ordinary first walk in its own Kind cluster (`firemud-playable-dev`, namespace `playable-dev`) and walks two players between its first room and the one beside it. The world, the characters and their positions are kept: running the tool again continues where it stopped.

The manifests are in [`k8s/overlays/playable-dev`](../../../../k8s/overlays/playable-dev). Everything there is off (zero replicas) until this tool starts it.

**It has only run on a cloud machine.** See [Proof](#proof) for what is and isn't tested.

## Run it

Use WSL (or Linux) with at least 10 GB of memory, as an ordinary user, not root: Game Session runs as the owner of your install folder, because it must own its private part of it. You need Docker, `kubectl`, `kind-0.33.0`, `setpriv` (part of util-linux, which Ubuntu always has) and Python 3.11 or newer with `grpcio`, `cryptography`, `PyYAML` and `websocket-client`. The Python used for the installed PLAY proof (`FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON`) works if it has all four; write its path wherever `python3` stands below. Running the first-walk test suite also requires the OpenSSL CLI (`openssl`).

1. **Give WSL its memory.** In `%UserProfile%\.wslconfig` on Windows, then `wsl --shutdown` once:

   ```ini
   [wsl2]
   memory=10GB
   swap=4GB
   ```

2. **Put the checkout on the commit to run**, with no uncommitted changes or untracked files. All commands below start in the checkout.
3. **Build the images first.** The [local builder](../../../build-local-smoke-images.sh) builds the base, eleven services and both install tools. It checks the source before building and again before assigning the commit tags. Keep the checkout unchanged until it finishes. On failure it drops its temporary image tags.

   ```bash
   FIREMUD_BUILD_INSTALL_TOOL_IMAGES=true bash dev-tools/build-local-smoke-images.sh "$(git rev-parse HEAD)"
   ```

4. **Let the build finish before you start the cluster.** Thirteen Pods and a Gradle build don't fit in 10 GB together. On a shared PC use the [heavy-job queue](../../../../design/developer-workflows/validation-and-runtime-proof.md) for the build and the walk.

5. **Write your creator terms.** Creating a world records that you, as its creator, accepted the operator's terms. The tool never supplies wording. Put the exact text to show in one file and the facts about it in another:

   ```json
   {"operatorLegalIdentity": "...", "operatorIdentityVersion": 1, "effectiveAt": "2026-01-31T00:00:00Z",
    "publicationEvidenceReference": "...", "noticeEvidenceReference": "...", "adultStatement": "...",
    "adultStatementPolicyReference": "...", "adultStatementPolicyVersion": 1}
   ```

   `effectiveAt` must be in the past. The two evidence references say where you published the text and where you gave notice of it. Account keeps both files for good at its first start, so check them now.
6. **Install.** The folder holds every key, so keep it private and outside any checkout. Keep its path short: a Unix socket in it may have at most 107 characters.

   ```bash
   python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py install \
       --folder ~/.local/state/firemud-first-walk --kind ~/.local/state/firemud-gameplay/installed-smoke/bin/kind-0.33.0 \
       --creator-terms ~/creator-terms.json --creator-terms-document ~/creator-terms.txt \
       --characters Ash Bryn \
        --world-content ~/src/FireMUD-games/content/first-playable/built/step-1.json
   ```

   `--characters` names the first and the second player's character. A name is one word of 2 to 20 letters A to Z, and other players see it and type it. It stays for good, so choose it now.
   Leave `--world-content` out to publish the small example world. The first run fixes the choice; see Content under [Steps](#steps).

   It stops at `creator-terms` and shows the terms as Account installed them. If you accept them, run it again with `--accept-creator-terms`; the other options are no longer needed:

   ```bash
   python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py install \
       --folder ~/.local/state/firemud-first-walk --accept-creator-terms
   ```

**Time.** On a cloud machine the installation took about 20 minutes with the images already built. The image build took about 11 minutes on the PC. The running cluster used at most 5 GB of memory in the cloud, also during a restart of all services. The step `signer` alone takes about 6 minutes, of which 5 are a fixed wait. Don't stop the tool or the PC during `signer`: its plan works for only 5 minutes and is made once.

**Stop and resume.** Do not interrupt `signer`, `keys`, `cluster` or `databases`; an interrupted step may not be resumable. See [When a step was cut off](#when-a-step-was-cut-off) for the exceptions and recovery restrictions before retrying. Where resumption is safe, finished steps are skipped, and a restart of the services that was cut off is run again first. `--until STEP` stops earlier, for example `--until coordination`.

Once `images` finishes, use a clean checkout of that same commit to resume, walk, play, restart services or register again. The tool checks the commit, tracked files and untracked files before it resumes any work, including an interrupted restart.

**Afterwards**, each with `--folder ~/.local/state/firemud-first-walk`:

| Command | Use |
| --- | --- |
| `status` | Shows the installed version, each step and the registration last recorded in the local journal, also while the game is open. It does not query World's current registration. When a complete published image set is recorded, `recorded-service-release` is the SHA-256 of its release schema, commit and all image references (sorted-key compact JSON, UTF-8); otherwise it is `unavailable`. This is the retained installer receipt, not live readiness or web-image proof. Existing incomplete-update and restore notices still apply. |
| `walk` | Repeats the walking proof. Like a repeat `install`, it checks both positions before moving either player. If someone has explored farther, use `play` to walk them back to either room named by the tool and try again. |
| `play` | Keeps the game open so that you can log in and walk by hand; see below. |
| `publish-world` | Publishes a second content version while the first stays open. See [Publish another version](#publish-another-version). |
| `update` | Moves the installation to another version and keeps the world; see [Update](#update). |
| `play --service` | Keeps the game open for a service manager; see [Always on](#always-on). |
| `public` | Gives the game a public name; see [Always on](#always-on). |
| `backup`, `restore` | Saves the world to a folder and puts it back; see [Backup](#backup). |
| `restart-services` | Stops and starts all services on the same data. |
| `reregister` | Run it after a machine, WSL or Docker restart. Every process is new then, so World and Account refuse until they are observed again. If Docker didn't start the node, first run `docker start firemud-playable-dev-control-plane`. |
| `discard --kind ...` | Gives up an installation that has no tenant yet. |

**Walk by hand.** `play` prints exactly what to type for Telnet and which page to open in a browser, and keeps the game open until you press Ctrl+C. It listens on this machine only, on ports 2323, 8080 and 5173. The page is the web client's own `/play`; run `npm ci` in `web-client` once before the first time. The two players' passwords go into a private file that is deleted when you stop. If a service behind one of these ports restarts, the first connection after that fails and the next one works. Nobody can PLAY while neither `play` nor `walk` runs, because only this tool answers the check that PLAY makes.

**Logs.** The tool prints one line per step and one reason when it stops. For a service's own log:

```bash
kubectl --kubeconfig ~/.local/state/firemud-first-walk/kubeconfig --context kind-firemud-playable-dev \
    --namespace playable-dev logs deployment/account-service --container account-service
```

Use `get pods` in place of `logs ...` for an overview. Only read this way; don't change anything by hand, except for [stuck moves](#stuck-moves).

## Publish another version

From the installed checkout, supply the next built file. You can leave `play` or `play --service` running.

```bash
python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py publish-world \
    --folder ~/.local/state/firemud-first-walk --world-content /path/to/next.json
```

The creator publishes a second release of the same game. Players stay in the original release. The command never launches a game, moves a character or changes the entrance. It prints the two version IDs after reading back the sealed release. Only one second release is supported here.

The private `successor` directory holds the new content and its own operation IDs and receipts. Repeat the command after an interruption. Once the copy is recorded you may omit the file. Only an explicit content refusal before commit lets you replace it. The same [publication recovery limits](#steps) apply as for installation. An update, restart, backup or restore needs the publication to finish first. Backups include the directory. As with the original installation, restoring database state from before a publication does not restore local files. A missing release or mismatched receipt needs owner reconciliation.

## Update

`update` moves an installation to the version of the current checkout. It keeps the world, the accounts, the characters and where they stand.

1. Stop `play`. One command at a time holds the folder.
2. Keep the installed version's checkout, and put another checkout on the new commit, with no uncommitted changes.
3. Pull the new version's images and describe them in a release file:

   ```json
   {"schema": "firemud-playable-release/v1", "commit": "<40 hex digits>",
    "images": {"account-service": "registry/name@sha256:...", "...": "..."}}
   ```

   The file names the nine services, `account-jwt-materializer` and `firemud-game-session-migration-driver`, each by digest. Every image must carry the label `net.firedevops.firemud.play.source` with that commit. `install` takes the same `--release FILE`. For images that you built yourself as in [Run it](#run-it), take the digests from `docker image ls --digests`; Docker shows them only when it keeps its images in the containerd store.
4. From the new checkout:

   ```bash
   python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py update \
       --folder ~/.local/state/firemud-first-walk --release ~/release.json
   ```

First it checks everything that can be known beforehand and changes nothing. Then it stops all services, PostgreSQL and Redis, copies their data inside the node, starts the new version and logs both players in without moving them. If that fails, or a character is in another room, it puts the old version and the old data back. Whoever plays during an update is disconnected.

Before changing any manifests, the tool syncs the finished copy under its final name and records in the installation journal that recovery needs it. If that copy is missing, recovery keeps the services stopped. An interruption before copying starts can still restart the unchanged version. A copy that an interrupted command left running in the node is waited for, up to ten minutes, before anything else writes there or a store starts.

Use the [required Account and Game Session images](../../../../design/architecture/infrastructure/deployment-environments.md#ordinary-first-walk-in-playable-dev) on both sides of the update. Account must enforce browser logout and Game Session must resume pending item and action dispatches. Use a checkout with both checks, including for a downgrade. A missing or incorrect capability label stops the update with exit 10. If recovery cannot verify a saved or deployed image, it keeps services stopped with exit 30. Keep the folder, node and copy intact. Recover the exact pinned image and retry recovery before opening play. If that image lacks the required behavior, keep the services stopped for owner reconciliation. Never relabel an old image to make it pass.

Data that was put back is marked before Game Session starts, so that it keeps every old command record ([retention and recovery](../../../../design/architecture/system-architecture-ticks.md#command-retention-and-recovery)). The next registration removes the mark once no command from that data is open.

| Exit code | Meaning |
| --- | --- |
| 0 | The new version runs, or exactly these images were already installed. Other images of the installed commit count as a new version. |
| 1 | It stopped before it changed anything, for a reason that can be fixed: a missing image, a wrong checkout, too little disk space. |
| 10 | The installer refused this version on its compatibility checks. Nothing was changed and the old version still runs. |
| 20 | The new version failed. The old version is back on its old data. |
| 30 | The tool could not confirm the final journal write or finish putting the old version back. Keep the installation folder and the node. If the required copy is missing, recover it before retrying. Otherwise run `update` again to check the recorded version or finish recovery. |

**Exit 10** means the installer refused the release and left the installed version running. It refuses installations made before characters had names and before coordination records and caches moved to separate Redis servers. It also refuses a release if an applied migration has changed or disappeared, or a new migration would run before one already applied. Other causes include a change to Game Session's Redis scripts, the settings or version of Coordination Redis, or the major version of PostgreSQL. A release can also require a key made only at installation, a change to the namespace, a volume or a volume claim, or a change that Kubernetes refuses to make to an installed object.

Passing these checks and the post-update smoke verifies the checked migration and installation compatibility conditions, and that both players can log in, look around and remain at their previous positions. It is not proof that every saved item or other progress was preserved. The existing [service-owned migration and data-preservation requirements](../../../../design/architecture/system-architecture-database-migrations.md#version-aware-migration-checklist) still apply to releases that change saved data.

An update or restore that would apply Account V1064, Game Design V1040, V1041 or V1042, or World V1082 or V1083 requires a new installation. These migrations change how the services read published worlds and leave the previous records in their old format. V1042 requires an item digest and byte count in the world header, even for a world without items. Later updates can keep a world already using the new format.

Once the [kept playtest world](../../../../design/architecture/decisions/adr-0188-one-kept-playtest-world-before-v1.md) is installed, the usual fix is a release that passes these checks and [converts the data once](../../../../design/architecture/decisions/adr-0185-no-data-carry-over-before-v1.md#decision) during the update if needed. Starting a new world is a fallback that needs the owner's agreement.

An update that would apply Game Design V1039 also stops with exit 10. Game Session's saved realm policy uses an older format that the migration cannot rewrite. The tool checks this before shutdown and also refuses to restore a backup across that change.

**Which checkout.** `play`, `walk`, `restart-services`, `reregister` and `install` run only from the installed version's checkout, because they describe that version to Account and World. `status` shows which one the journal records. Exit 0 means the new checkout. Exits 1, 10 and 20 leave the old one. After exit 20, the old checkout's next `play`, `walk` or `reregister` registers the old version again. After exit 30, finish recovery before starting play.

## Always on

`play --service` is `play` for a service manager. It has no page and writes no password file. It listens only on 127.0.0.1, by default on 2323 for Telnet and 8080 for Gateway; `--telnet-port` and `--gateway-port` change that. At each start it starts the stopped Kind node, waits for every service and registers the installation again, so it also recovers from a restart of the machine. It ends with an error when a service restarted by itself, because World and Account refuse until the new process is registered; the service manager then starts it again. A systemd unit:

```ini
[Unit]
After=docker.service
Requires=docker.service

[Service]
Type=notify
User=<owner of the install folder>
WorkingDirectory=<checkout of the installed version>
ExecStart=<python3> dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py play --service --folder <folder>
TimeoutStartSec=30min
Restart=always
RestartSec=10
# Damaged data: only a restore helps.
RestartPreventExitStatus=40

[Install]
WantedBy=multi-user.target
```

`systemctl enable --now` starts it now and after every restart of the machine.

Stop the unit before any other command except `status`: only one command at a time holds the folder.

**Public name.** By default the game accepts only a page on this machine. Give the proxy's HTTPS origin without a path. Omit port 443 and include any other port, such as `:8443`. To let a proxy on this machine publish it:

```bash
python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py public --folder ~/.local/state/firemud-first-walk \
    --origin https://play.example.org
```

All services restart once, and later versions keep the name. From then on Gateway accepts only that page, so the page that `play` can serve on this machine no longer works. This tool opens nothing to the outside. The proxy owns the public certificate and ends TLS for both ways in:

- Telnet: `play --service` now also listens on 127.0.0.1:2325 (`--telnet-proxy-port`), which leads to TCP Proxy's listener for an edge that already ended TLS ([ADR 0033](../../../../design/architecture/decisions/adr-0033-public-player-facing-telnet-requires-tls.md)). The proxy proves itself there with the certificate and key in `telnet-edge/client.pem` in the install folder, and checks TCP Proxy against `telnet-edge/ca.crt`. Every connection must start with a PROXY protocol header that names the player's address, and ask in TLS for the server name that starts with the same address, as [TCP Proxy's configuration](../../../../design/architecture/microservices/tcp-proxy-service/configuration.md) describes. The listener's certificate covers those names. Only `public` ever replaces those two files; reload the proxy after it. Never publish port 2323.
- Browsers: send only `/ws/game` and the `/api/account/auth` paths that `/play` uses to Gateway, and replace `X-Forwarded-For` with the real address. Gateway believes that header from 127.0.0.1.

**Certificates between the services** are valid for one year, and nothing renews them. `status` shows until when. An installation that should live longer needs that work first.

### Clock for public play

Use a synchronized 64-bit Linux host with glibc. Before opening any forward, `play --service` checks that the one Kind node has the recorded identity and this host's boot ID. All the services and stores, including Account, Game Session and PostgreSQL, must run on that node. The tool rechecks placement while serving. Several machines would need a separate bound on their clock differences throughout each credential's lifetime.

A proxy can reach a forward before the service manager hears that the game is ready. The tool checks time before each launch and listens for clock steps while sampling synchronization every half second. It reads the kernel's time and error estimates without setting the clock. The host needs a reliable time source. The kernel report cannot independently verify that source.

The [LOGIN guard](../../../../design/architecture/system-architecture-jwt-and-token-contracts.md#initial-gameplay-login-disposal) leaves 50 seconds after the token lifetime and clock allowances. Small corrections are fine. Public play stops if the clock falls behind by more than that margin within a guard, loses synchronization, reports an error bound above five seconds or cannot be read. The tool stops its forwarding processes even if PLAY is busy. Interactive `play` with a public name uses the same checks. A private installation's interactive play and the `walk` command stay available.

**After a power cut or a crash.** The tool could not close public play properly then, so the next start keeps it closed first. It waits until the clock is synchronized and at least 360 seconds have passed since the last possible LOGIN, and then opens by itself. That takes about six and a half minutes from the moment of the crash. The same happens after the machine lost its time synchronization or its clock could not be read. An orderly stop or restart needs no wait. `play` with a public name waits in the same way.

**Clearing a clock hold.** If the clock moved back, also while the tool was not running after a crash, the time was wrong before or is wrong now, and the tool can't know which. Automatic restarts cannot clear that hold, because somebody must look first. Stop the service, correct the host's time synchronization and run this from the installed checkout as the installation owner, with the cluster running:

```bash
python3 dev-tools/hosted/account-bootstrap/first-walk/first_walk_install.py clear-clock-hold --folder ~/.local/state/firemud-first-walk
```

The command opens no ports. It requires synchronization and at least 360 seconds past both the highest observed wall time and the latest [retained LOGIN issuance](../../../../design/architecture/microservices/account-service/runtime-and-data.md#login-and-play-attempt-retention) on the Account primary. That includes a token issued during a jump ahead and back between samples. An abrupt exit leaves the hold armed with up to 30 seconds of extra time. If more time is needed, the command reports the remaining seconds. Try the same command later. Start the service only after success. There is no override for a clock that was far ahead.

The local hold in `public-clock.json` stays outside world backups. Before replacing data during a hold, the tool preserves the latest issuance time from the outgoing world. If it cannot establish that time, the data restore can finish but the hold cannot be cleared. A backup during a hold records the time before it stops the game, and is refused if it can't. A restore that replaces an interrupted backup or restore keeps the time that one recorded. Never delete or edit the record.

This check protects access through the tool. Closing a forward gives no proof that an existing connection has ended or that a token has been revoked. Game Session can still retry LOGIN cleanup in the background. An `EXPIRED` receipt only records elapsed time.

## Backup

`backup --to DIR` writes the world, the accounts, the characters and the positions to a new or empty folder with mode 0700. The game stops for a few minutes, because PostgreSQL and Redis must be copied at the same moment. A folder without `backup.json` is not a complete backup. It also holds everything secret about the installation, in `installation.tar.gz`, all keys and passwords, the public proxy's certificate and Account's signing key, and in `cluster.tar.gz`, Kubernetes' own store and keys. Whoever has a backup can act as the server, so encrypt it before it leaves the machine.

`restore --from DIR` replaces the installed data with a backup and starts the game on it. Everything that happened after the backup is lost, so say what becomes of the present world: `--to DIR` saves it as a new backup first, and `--discard-current` loses it for good. Use the second one if the present world no longer starts. The installed version stays; it may be newer than the backup as long as it only added migrations that keep the [installed world](#update).

If a restore was interrupted, run `reregister` from the installed checkout to finish it. If that world cannot start, use `restore --from DIR --discard-current` with a good backup, for example the one saved with `--to`. The same command goes on when `--to` could not save the present world because that world no longer starts. The tool checks and stages the replacement before it switches away from the unfinished restore. An interrupted version update must still roll back first.

**After a restore, repeat what protected an account.** The accounts return as they were at the time of the backup: an old password works again, a blocked account is open again, and a sign-in that was ended may be valid again until it runs out. Before players come back, repeat every block and password change made since the backup. If someone broke in, change all passwords.

If `backup` is cut off, delete its target folder. It can hold keys although it isn't a complete backup.

Restore only a backup that you know is yours. The digests in `backup.json` show damage, but not whether somebody replaced the files. `restore` refuses data with anything but plain files and folders of the four stores.

**Lost Redis data.** Coordination Redis and PostgreSQL only work together from the same moment. If Redis's folder is emptied or damaged, or one of the two is put back by hand, every PLAY is refused for good. So the tool compares a value that every PLAY and every leaving changes in both, before it registers the installation, before an update and before a backup. If they don't fit, it closes the world, stops with exit code 40 and makes no backup, so the older ones stay the newest. Starting it again doesn't help: `restore` the last good backup. With `--to DIR` the damaged world is saved first, and can't be played if it is restored later. A service manager must not restart `play --service` after exit code 40 (`RestartPreventExitStatus=40` in systemd).

A backup returns only to the installation it came from. World's launch is tied to this exact cluster and namespace, and `restore` can't move it to another one yet. Each backup already holds what such a move would need and what can't be made again: `installation.tar.gz` and `cluster.tar.gz`. `restore` checks that all files of the backup are whole, and changes nothing if one is not.

## Steps

`keys`, `terms`, `characters`, `content`, `cluster`, `images`, `manifests`, `backing`, `migration`, `databases`, `coordination`, `account-and-design`, `signer`, `creator`, `creator-terms`, `players`, `tenant`, `draft`, `target`, `owners`, `deliver`, `commit`, `publish`, `game-session`, `register`, `launch`, `issuer`, `ingress`, `browser`, `join`, `assignment`, `walk`.

- **Signer.** Account orders its own signing key and [the materializer](../../../../k8s/account-jwt-materializer/README.md) writes it; this tool never has it. Game Session runs once in a mode that only proves it knows the public key, then stops until its own turn. The order is that of [ADR 0014](../../../../design/architecture/decisions/adr-0014-phased-jwt-signing-key-rotation-and-readiness.md).
- **People.** The tool registers three accounts through Account's own registration code: the world's creator and two players. Each has its own password in the private folder. Their email addresses stay unverified and the tool claims nothing else: only sign-in by emailed code needs a verified address, and this walk signs in with a password. Account allows eight accounts in one installation and refuses more.
- **Creator and players.** The creator authors the world and orders the characters but never plays: a creator's own membership doesn't allow play, and JOIN leaves an existing membership unchanged ([ADR 0025](../../../../design/architecture/decisions/adr-0025-explicit-open-enrollment-membership.md)).
- **Coordination binding.** Account trusts one exact Redis process while it creates a tenant. After a Redis restart the tool writes a higher fence, under the database lock that Account holds during such a creation.
- **Browser.** A browser connects with a single-use token ([ADR 0029](../../../../design/architecture/decisions/adr-0029-single-use-gameplay-connect-token-carriage.md)). A new Coordination Redis can't say which tokens were already spent, so Gateway refuses all browsers until every older token has expired. The tool waits for that and then opens it, here and after `restart-services` and `reregister`. The same wait starts when Gateway loses an answer from Redis while it spends a token, or finds Redis above 90% of its memory limit. If browsers are refused for more than a minute while Telnet works, run `reregister`. Telnet doesn't depend on any of this. The automated walk closes the browser connection if a command times out, even when WebSocket control frames are still arriving.
- **Join.** Gateway and TCP Proxy start first. Then each player joins over Telnet as anyone would: LOGIN, WORLDS, REALMS, JOIN, LOGOUT. Joining needs no INITIAL signer; only PLAY does.
- **Character.** You choose only the name. The creator signs in and orders one preseeded character with that name for each player, Account records the order and Game Session carries it out. If Account answers that a player hasn't joined or may not play, nothing was ordered: the tool stops, and the next run lets the players join first. Account also refuses a name that another character of the world has, in any letter case.
- **Walk.** Telnet over TLS for the first player: LOGIN, WORLDS, REALMS, JOIN, PLAY, HELP, LOOK, one step to the room beside, LOOK, back, LOOK, and once more to the other room. The way comes from the content file: an exit of the starting room that leads to a differently named room in the same region and has a way straight back. The first one to a room with a name no other room has is used or, if there is none, the first of the others. The installer checks for that round trip before it retains the file. The walk knows rooms only by name. So if both names are used more than once, it can't tell these two rooms from another pair with the same names and directions. While the first is still connected, the second player does the same, and the first must still be in the other room. The walk reads the room name from the header immediately after `OK LOOK`. A description can span lines and mention other rooms. LOOK names other players in the room, and the walk ignores those lines. The second player then returns through the browser and walks on from there. After every move by the second player over either connection, the first player must still be in the other room. Then all services restart and both players must still be in that room at their first PLAY, the first over Telnet and the second from the browser connection. A public WebSocket without a connect token must be refused.
- **One Game Session.** A planned restart scales the Deployment to zero and waits for the old Pod to disappear. If a stop was interrupted, let it finish before starting again. A terminating Pod still counts, even when a replacement already looks ready. The installer cannot guarantee that two processes never overlap during an automatic Kubernetes replacement.
- **Only changer.** One lock per folder. Don't change the namespace by hand while an installation exists.
- **Revoke first.** Every cluster change first revokes World's current registration and reads that back. If World still serves the old one, nothing is changed. After a registration that was cut off before World answered, the tool first waits 70 seconds. World rejects calls already cancelled or expired when admitted under the serialisation lock. The deadline alone does not establish the final outcome; the existing serialised revocation and outcome-reconciliation contract still applies. Only a new observation, registered as a new artifact, restores it. Starting Gateway and TCP Proxy counts as a change too.
- **No blind retries.** Operation IDs are written down before use. A lost reply is read back, or the same operation ID is repeated where its owner defines that as the exact retry. `publish` also keeps its sign-in and repeats it for a minute, because Account lets only that sign-in continue a publication that stopped halfway. When that minute ends, the tool stops retrying and leaves the journal unchanged until you run it again. If the clock reads earlier than the saved sign-in time, the tool stops and keeps the original sign-in. Check the clock before trying again. A launch claim that was never used is replaced only after its 30 seconds are over and Game Session shows no attempt for it.
- **Keys.** A private key is mounted only in its own service's Pods; the tool refuses a manifest that says otherwise. The two CA keys, the operator key and the INITIAL signing key stay in the folder. Secrets reach `kubectl`, `psql` and `redis-cli` through standard input.
- **INITIAL barrier.** The tool signs Game Session's INITIAL reads with this installation's own RSA key while `walk` or `play` runs. It answers for the exact accounts of its two players and for nobody else. When a PLAY starts and when it ends, the tool checks that World's registration is unchanged and that both Coordination Redis processes are still the registered ones. It doesn't compare the other services' Pods; the answers in between reread only their own row. `play` can't know when you type PLAY, so there one such check window follows another, each ending 30 seconds after the last answer. It refuses run-owned fixture trust, the fixture request format and a Redis that restarted after the registration.
- **Content.** `--world-content` on the first run names the built content file of the world to publish: its zones, rooms, exits, starting room, [people, portable items, fixed objects](../../../../design/architecture/microservices/game-design-service/api-contracts.md) and HELP topics. Publishing keeps the descriptions, starting rooms and dialogue in the reviewed version. It does not run dialogue or evaluate visibility conditions. Without it the tool uses the small [`example-world.json`](example-world.json). The tool keeps a private copy and writes down its SHA-256 and the Git commit that holds it. The walking proof prints HELP and LOOK responses, so its stdout may include authored room names, descriptions, the names of things and HELP topic text. Treat proof stdout and any captured installation output containing it as private. Account checks the content, and the tool checks that the prepared Draft matches the authored content, including the permanent keys, starting room and exit destinations, before it commits. If Account refuses the file, it names the entry and the rule and nothing is published: correct the file and repeat with `--world-content`. The file can be replaced only after such a refusal. If a `prepare` or `commit` reply was lost, repeat the command with the same content.

## When a step was cut off

- If **`signer`** cannot read Account's validator list, run the same command again. A successful read showing a missing or restarted validator still means you must start over.
- **`migration`** starts over by itself when you repeat the command: the tool removes its two Pods and empties the storage, which no service has used yet.
- **`keys`, `cluster` or `databases`** can't be repeated safely once it has begun. The checks before it can: if Docker is stopped, a cluster of that name exists or PostgreSQL doesn't start in time, solve that and run the same command again. If one was cut off and its result can't be proven, the tool stops for good. The same goes for a `signer` plan that expired unused, and for a `tenant` that Account could not confirm in time. No world exists yet, so start over: run `discard`, then use a new, empty folder. `discard` deletes only the cluster this folder created, which it proves by the folder's own marker, the node's mount and its ID. It refuses once `tenant` has finished.
- **`LAUNCH_AUTHORIZATION_LOST`** means that Game Session recorded a launch, but Account's one-time permission for it never arrived in time. That launch can never run, and nothing was started. Run `install` once with `--new-launch`.
- **`LAUNCH_ENDED`** means that the launch ran out of time before World started the game. Account settles that by itself. Wait a few minutes and run `install` again.
- **`LAUNCH_HELD`** means that World's game is running, but the launch ran out of time before players were let in. Run `install` once more in case a service was briefly unavailable. If it appears again, no retry can finish the launch, and it needs [manual reconciliation](../../../../design/architecture/microservices/account-service/runtime-and-data.md). Keep the cluster.
- **`publish`** with no confirmed result has an unknown publication outcome, not proof that publication cannot be continued ([why](../../../../design/architecture/microservices/account-service/runtime-and-data.md)). Retain the cluster and existing folder while the outcome is unknown. Stop and escalate to the recovery owner to establish whether continuation or cleanup is authorized before removing any state.

  ```bash
  env -u DOCKER_CONTEXT -u DOCKER_TLS_VERIFY -u DOCKER_CERT_PATH DOCKER_HOST=unix:///var/run/docker.sock \
      KIND_EXPERIMENTAL_PROVIDER=docker /path/to/kind-0.33.0 delete cluster --name firemud-playable-dev
  ```

- **After `publish`**, never delete the cluster by hand: it holds the world. The separately documented [owner-approved new-world procedure](../../playtest/README.md#start-a-new-world) is subject to its explicit confirmation and reset-safety checks.

## Stuck moves

If World or Entity never answers for a batch, that region stops until a person has looked at it. Look, but do not change anything: sending a batch again by hand is only a proposal and [not authorized](../../../../design/architecture/system-architecture-ticks.md#planning-sealing-and-finishing), for moves and for item changes alike, so the region stays stopped. Inspect it with [the runbook](../../../../design/architecture/system-architecture-tick-incident-runbook.md#unanswered-regional-moves-in-playable-dev). The step `game-session` creates the database role that it uses, `firemud_command_operator`, with only the rights that proposal needs and no login; do not use it yet. Open the database as below, type the password `postgres` from `keys/passwords.json` in the installation's folder, and start with `SET search_path = game_session_service;`.

```bash
kubectl --kubeconfig ~/.local/state/firemud-first-walk/kubeconfig --context kind-firemud-playable-dev \
    --namespace playable-dev exec -it deployment/postgres -- psql -U postgres -d game_session_service
```

## Proof

Run the tests with `python3 dev-tools/hosted/account-bootstrap/test-first-walk-install.py` and `test-first-walk-update.py` and `test-first-walk-service.py` beside it. The installation tests require the OpenSSL CLI (`openssl`) on `PATH`. They cover the exact order, resume, refusals, key custody, the signer's order and its lost or expired plan, terms, assignment, the rendered overlay and its settings, mounts and ports against the Java sources (needs `kubectl`), real mutual TLS on loopback (needs `grpcio`) and the INITIAL signer's socket. The trust files that the tool writes are also read by the real Java parsers in `AccountFirstWalkSignerTrustFilesTest` and `FirstWalkBindingTest`.

On a cloud machine, an installation went through every step without help in about 20 minutes, with the images already built. The whole walk passed on Telnet and from a browser connection, with all services restarted in the middle. After a restart of the machine `reregister` brought it back in about three minutes. When Game Session was killed in the middle of a MOVE, the move was finished once and the player could go on after about 90 seconds. The same held for two players, both when both were moving and when one was moving while the other was in PLAY. `play` was used by hand over Telnet and on the `/play` page in Chromium.

`update` was tried on such an installation with prebuilt images. A version with a new migration in Account, Game Session and World was installed in about five minutes, and both players stood where they had stopped. A version that had changed an applied migration was refused with exit 10 while the game kept running. A version whose migration failed was undone with exit 20 after about ten minutes, most of it waiting for the new services, and both players could go on in the old version.

`play --service` was tried on the same installation. It let both players in through its ports and closed within seconds when it was stopped. After World's Pod was killed it ended by itself, and the next start had the game open again in less than two minutes. `backup` took two and a half minutes. After it a player walked to the other room, and `restore` brought the player back to where the backup had them.

A second installation was then run the way the playtest server runs it: as another user than the owner of the checkout, with [the server's HAProxy configuration](../../playtest/README.md) in front and a public name set. `update` brought it from an earlier commit to a newer one with three new migrations in six minutes. One player walked over Telnet through HAProxy, TCP Proxy and Gateway, and another signed in and played on `/play` in Chromium through the same HAProxy. TCP Proxy refused a connection without a client certificate, with another service's certificate and without a PROXY header, took IPv4 and IPv6 addresses from the header, and closed the sixth connection of one address while another address could still connect. A `backup` and a `restore` that were killed while they copied data were both repaired by the next start of `play --service`, and a backup without Redis's data was refused before anything changed. The cluster used at most 6.2 GB of memory and the whole machine 6.7 GB, both during the update.

CI repeats an installation and a walk on both connections with `first_walk_smoke.py`; see [PR Smoke](../../../../design/developer-workflows/validation-and-runtime-proof.md#pr-smoke).

**Not proven:** any other machine, and an installation with less memory or a slower processor. The first PLAY after a restart is the slowest: 16 to 20 seconds on the cloud machine, with its last step at 3.4 to 4.4 of 8 seconds, and let in after 6 of 6 restarts. With two of the four processors kept busy it took 24 seconds and was about 13 seconds into Account's 15-second lease, so a much slower machine would be refused. Logging in again and repeating PLAY then works, because the services have warmed up.

**Known gaps:** only the two players this tool registered can enter, because the INITIAL signer answers for nobody else and only while `walk` or `play` runs. Services connect to PostgreSQL over TLS without checking its certificate, because their JDBC settings have no option for it. All Pods run on one node, so nobody can stand in between without already controlling that machine; the option must come before the database ever leaves it. The network policy lets the Pods of this namespace reach each other, because every private listener, database and Redis checks who is calling. The installed API egress rule is limited to the node's current address; the tool refreshes that rule when the node address changes after a restart. The registration records `automation-runtime` and `plugin-store` as unproven gaps with their writer off; that rests on the deployed settings, not on a check of their code.
