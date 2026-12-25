# Walking route: PR map (updated 25 Dec 2026, 11:45 PM NZ)

#3640 (authoring) and #3642 (World half of launch) are merged. The open PRs stack on develop: #3643 (`/play` page and PR Smoke; its base must change to develop) < #3646 (Account half of launch) < #3645 (Game Session half of launch) < #3647 (login) < #3650 (character assignment) < #3651 (service startup) < #3652 (ending sessions). The whole walk was built and passed on `claude/project-thread-5lvtuo`.

Branches without a PR: `claude/startup-review-fixes-20261225` c35e0d444e (unfinished fixes for #3651), `claude/look-and-move-20261225` 19ab7141b9 (row 5), `claude/interrupted-moves-20261225` e0b0eee61a (row 5b, on row 5).

## What's left after #3647 (agreed 25 Dec)

Ben: a reasonable number of PRs, each with a clear boundary, under about 80 files at opening so review fixes have room, and no mixing of parts that have little to do with each other. These groups replace rows 5 to 9 of the older table below.

| Order | PR | About | Owner |
| --- | --- | --- | --- |
| 1 | Character assignment: register players, assign the first character | Open as #3650, 71 files (`claude/first-character-20261225`) | Login |
| 2 | Service startup: every backend service's private first-walk listeners, the signer, the Account sweep of expired holds | Open as #3651, 91 files (`claude/first-walk-startup-20261225`) | Authoring |
| 3 | Ending sessions and expired attempts | Open as #3652, 74 files (`claude/end-gameplay-sessions-20261225`) | Login |
| 4a | Account's and World's answers to Game Session's admission checks: is this admission still valid, and World's first-walk placement | 36 files (`claude/admission-answers-20261225`), on #3652 | Login |
| 4b | First admission behind PLAY, with PlaySwitches, region custody, the region incarnation source and the INITIAL barrier source | 55 files (`claude/first-admission-20261225`), on 4a | Login |
| 5 | LOOK and MOVE for players, all region execution (RegionExecutor, RegionServing) and World movement, the Gateway and TCP proxy first-walk configurations, the Telnet end-to-end test. Built on `claude/look-and-move-20261225` (the edge config patch is already in it) | 75 files | Authoring, after 4b |
| 5b | Launch's crash recovery for MOVE (World V1081, Game Session V1093). Built on `claude/interrupted-moves-20261225` | 50 files | Authoring, straight after 5 |
| 6 | Install tool, playable-dev overlay, whole-walk test | 50 files | Launch |
| 7 | Browser connection | 90 files, watch the size | Login |

Where each PR's code is:

| PRs | Branch | Final commit | State |
| --- | --- | --- | --- |
| 1, 2 | `claude/world-authoring-publish-20261225` | f358f8c604 | Merged as #3640, with #3641 folded in |
| 3, World half | `claude/world-first-walk-registration-20261225` | 33dbb65bea | Merged as #3642 |
| 5 | `claude/first-walk-startup-20261225` | e62b052bda | Open as #3651. Authoring thread cut it from the commit launch sends once the whole walk passes on the newest code (not 83acf1eb74: 14 faults were fixed after it). Opens after login's PR. Scope below |
| 3, Account half | `claude/world-launch-account-20261225` | 782460214f | Open as #3646 on #3644 (39 files). Login thread owns it |
| 3, Game Session half | `claude/world-launch-20261225` | 5761e62ff0 | Open as #3645 on #3646 (43 files). Login thread owns it. The issuer opening step is in #3647 |
| 3, 5, 8 | `claude/project-thread-5lvtuo` | be689fcf5f | Launch built; startup and install tool partly. Holds authoring up to f1d9bd6e12, which lacks only a one-line test correction (09999dfc59). See launch/WRAP-UP.md |
| 4, 6, 7, 9 | `claude/project-thread-u9tvp1` | fff3ed6d46 | Joined with launch's 8b3a9013d3. The whole walk passes locally on Telnet and from a browser, with Game Design's answers as stand-ins (and, on Telnet, Gateway and the TCP proxy) |
| 4 | `claude/ordinary-login-on-launch-20261225` | 2e794581c8 | Open as #3647 on #3645 (70 files). World's placement, MOVE and LOOK go in 6 and 7, not here |

## What the startup PR holds (agreed with launch, 25 Dec)

- **In it:** every service starting in first-walk mode with its own identity, listeners, purposes and byte limits, including Gateway and the TCP proxy; the Account sweep; OrdinaryFirstWalkAccountOwners, PlaySwitches, RegionServing and PlayerSources; the issuer bootstrap and the INITIAL barrier observation source. Split if too big for one review, by where the code belongs.
- **With login's PRs:** expired-attempt settlement (Account V1061, Game Session V1092) in "Ending sessions"; OrdinaryFirstWalkAdmission in "First admission".
- **Stays with launch (PR 8):** `k8s/overlays/playable-dev`, `dev-tools/hosted/account-bootstrap/first-walk`, the first_walk ACLs in `kind_coordination_tls.py`, the `renovate.json` line, and OrdinaryFirstWalkCluster with the whole-walk test.

## Browser connection (added 25 Dec, 4 PM)

The install tool supplies the keys, Redis user and settings since 0c89ed8435; a cluster run of it is still going. The full list is in Gateway's `configuration.md`, section Browser Connection.

- Redis user `gateway_coord_app` on `redis-coord`, limited to `gateway:connect-token:{gateway-connect-token-replay-v1}:*`, mounted for Gateway as `gateway-coordination/{username,password,ca.crt}`. Account's `account_coord_app` also needs `HGETALL` on that family's `readiness` key.
- One RSA key pair: `connect-context-signing/private.pem` for Gateway only, `connect-context-verification/public.pem` for Game Session.
- Gateway's Account public-key mount, `firemud.first-walk.browser.origins`, `firemud.gateway.replay-domain`, and Game Session's authenticated listener with its TLS bundle.
- One operator step after every new or reset Coordination Redis: wait out the quarantine, then reopen on Gateway's loopback port 17689.

Migration: Account V1062 (login's, in Account; no other thread should take that number).

## The PRs

File counts are estimates from Dot's 23 Dec census.

| # | PR | Owner thread | Files | Needs |
| --- | --- | --- | --- | --- |
| 1 | **Authoring 2a: commit the world.** Account orders and Game Design commits the reviewed rooms and realm entry policy through a private commit-only purpose. | Authoring | Merged as #3640 | #3546 |
| 2 | **Authoring 2b: publish the world.** Game Logic, World, Entity and Automation take part in one publication; empty-assets mode with no stored object; publish-only purpose; first-walk creator terms. Merged into 2a if the total stays under about 80. | Authoring | Built, in the same PR as 1 | 1 |
| 3 | **First-walk registration and launch.** World's first-walk registry and roster, LAUNCH_FIRST_WALK grant, one LaunchFirstWalkRealm call, the active instance and its public admission pointer. | Launch | 70-90 | 2 |
| 4 | **Ordinary login code.** The Account code that signs and checks with the keys, and LOGIN, WORLDS, REALMS and JOIN over Telnet and WebSocket. Off by default; tested with test keys. | Login | 50-70 | 3 |
| 5 | **Normal service startup.** Creates, mounts and loads the signing keys, starts every service with its own identity, TLS and private listeners, turns on PR 4's code, and adds the production sources for the three protected inputs. | Launch | 70-90 | 4 |
| 6 | **Character and admission.** Assign the player's character, first admission behind PLAY, returning and second players (routes cfe6123e and 5eabd1a9). Must also settle an expired assignment (route 82bba390, see interface 5). | Login | 80-95 (split by behaviour if it isn't one reviewable piece) | 5 |
| 7 | **LOOK and MOVE for players.** Region executor and tick started, LOOK and MOVE passed through from PLAY. | Launch starts the executor; Login passes commands through | 40-60 | 6 |
| 8 | **Install tool and walking proof.** Installs it all, then proves walking on Telnet and WebSocket and again after a restart, with the school and forest rooms as content. | Launch (needs Ben's PC) | 60-90 | 7 |
| 9 | **Browser connection (ADR 0029).** Single-use connect token: Account issues it, Gateway checks and spends it, Game Session accepts LOGIN, PLAY, LOOK and MOVE behind it. Own second switch `firemud.first-walk.browser.enabled`, off by default; Telnet needs none of it. | Login; launch for the installer inputs | about 90 with docs and tests, not split yet | 7; the installer inputs below |
| 10 | **Plain text play page.** `/play` in `web-client`: sign in, text area, one input line. Tested in Chromium against a stand-in server only. | Login | 14 | 9; the page itself can go up on its own |

## Needed before switch-on

Review routes to read in FireController: c2a8132b, c7fab889, fc059da4, 64ab8aad, 621601b2, 7fd7a241, 2dbb27d3 and 19d01138 (still open and unassigned).

## Interfaces

1. **Authoring to launch.** The published release: canonical tenant and Version UUIDs, Game Design version row id, release and publication operation ids, realm-policy revision, manifest digest. Launch reads the committed release from Game Design and World by those ids. It never takes the values from a caller. World's `startLocation` for that Version is the start room.
2. **Authoring to login.** `RealmEntryPolicy` schema 1, `PRESEEDED_ONLY`, `SHARED`, visible, public production, for one world slug and one realm slug, committed in authoring 2a.
3. **Launch to login.** One ACTIVE World instance plus the OPEN admission pointer; World's first-walk registration row is the currentness authority (no new signer). Login refuses a missing or revoked row.
4. **Signing keys.** Login owns the Account code that signs and checks with the keys (PR 4). Launch owns creating, mounting and loading them at startup (PR 5). Login exposes one Account signer owner that takes already loaded key material and reports ACTIVE; launch supplies the material and checks for ACTIVE before any service serves. Nothing runs LOGIN before PR 5.
5. **Operator actions.** `DevOperatorAction.Kind` and `AccountDevOperatorAuthority` are shared. `CREATE_DRAFT` and `ASSIGN_PRESEEDED` exist. Launch adds only its own `LAUNCH_FIRST_WALK` kind; login adds nothing to the enum. Authoring 2 uses Account's existing original-Draft and selected-publication orders, not new kinds. **Any kind that takes an Account hold needs a permanent "not applied" answer from its target before it is enabled**: the target, under the same row lock as its write, either returns the committed receipt or keeps a refusal that blocks a late write; Account reads that back and only then releases the hold. Commit 0f89aa1091 does this for `CREATE_DRAFT`; login's branch follows it for `ASSIGN_PRESEEDED` in Entity (PR 6); the Account recovery work (above) adds it for `LAUNCH_FIRST_WALK` in Game Session. Account now also sweeps every expired hold itself, so a new kind must work through `TargetReadback.resolveExpired`.
6. **Migrations.** Authoring owns new Account and Game Design migrations. Launch owns new World migrations. Login owns new Game Session and Entity migrations. Account V1059 is reserved for launch; V1056 is login's; V1055 is unused. Ask before adding one in someone else's service. Edit your own unmerged migration; never stack a repair migration.
7. **Creator terms.** Every playable-dev Account owner must take its hosted terms from the one `AccountDevCreatorTermsInstallation.hostedTerms()`. The operator listener factory now takes that installation instead of `AccountHostedTermsService`. The installer (PR 8) supplies the terms text, operator identity and adult statement; nothing is made up in code.
8. **Shared files.** `GrpcRequestBytePolicy` and `OrdinaryDevAuthoringPrivateServerFactory`: add your own policy or purpose, change nobody else's.

## Settled, don't reopen

- First character is assigned (`PRESEEDED_ONLY`), not created by the player. `PLAYER_CREATED` comes later (about 37-60 more files).
- No new signer, no watcher, no fixture authority, no public authoring route.
- Everything is off by default and exists only in the `playable-dev` namespace.
- One login session lasts five minutes on the first walk; renewal is later work.

## Known dev limits

- An interrupted publication can only be continued while the original creator sign-in is still current. After that the playable-dev install has to be made again.
- The terms text can't be changed after the first install.

## Open points

- **Who coordinates MOVE (ADR 0056).** The ADR names Game Logic as MOVE's owner. Today Game Session calls World directly, in `CanonicalMovementExecutor` through `CanonicalWorldMovementClient`. That stays within the participant limit but differs from the ADR's words. If Game Logic takes that call: a Game Logic route/commit/receipt RPC and service that passes the exact dispatch through, World's MOVE peer changed from Game Session to Game Logic, and Game Session's movement client pointed at Game Logic. Rough guess from the files that use it today, not a count: 12-18 files, no migration, plus one more hop per MOVE stage. The ADR is unchanged and nobody has decided; the coordinator raises it with Ben.

- **How the launch enters (ADR 0047).** The ADR says outside operator changes come in through the Gateway and then Logging and Admin. The first-walk launch instead uses a loopback listener inside the Game Session Pod that accepts only the install tool's certificate, with Game Session asking Account for the permission. It is off by default and exists only in `playable-dev`. The ADR is unchanged; it needs Ben's OK before anyone switches this on.

## LOOK and MOVE, and crash recovery (rows 5 and 5b)

- Row 5 is one commit on login's 111ddd8ec4. Row 5b is one commit on row 5. Both need moving onto login's next `claude/first-admission-20261225`.
- World V1081 follows V1080 in the catalog here, because V1080 registers itself in the stack. Launch's joined branch differs. World's catalog epoch is 27, Game Session's is 31 and the migration total is 141.
- Two tests in `OrdinaryDevRegionIncarnationSourceTest` fail until login's next push, which reads `controlled-first-walk-issuer-cohort.json` by path.
