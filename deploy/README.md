# deploy/ + db/

K3s manifests for the std-dive-logger backend. Self-contained — `homelab-infra`
only supplies the shared `app-deployer` identity (`KUBE_TOKEN`).

| | dev | prod |
|---|---|---|
| namespace | `std-dive-logger-dev` | `std-dive-logger-prod` |
| ws | `ws.std-dive-logger-dev.sthomas.ch` | `ws.std-dive-logger.sthomas.ch` |
| import-ws | `std-dive-logger-importer-dev.sthomas.ch`<br>`importer.std-dive-logger-dev.sthomas.ch` | `std-dive-logger-importer.sthomas.ch`<br>`importer.std-dive-logger.sthomas.ch` |
| autocomplete | `std-dive-logger-autocomplete-dev.sthomas.ch`<br>`autocomplete.std-dive-logger-dev.sthomas.ch` | `std-dive-logger-autocomplete.sthomas.ch`<br>`autocomplete.std-dive-logger.sthomas.ch` |
| analytics | Tailnet `/ops` (no public route) | Tailnet `/ops` (no public route) |
| frontend | `std-dive-logger-web-dev.sthomas.ch`<br>`std-dive-logger-dev.sthomas.ch` (separate repo) | `std-dive-logger-web.sthomas.ch`<br>`std-dive-logger.sthomas.ch` |
| gas tracker API | `ws.std-dive-gas-tracker-dev.sthomas.ch` | `ws.std-dive-gas-tracker.sthomas.ch` |
| gas tracker web | `std-dive-gas-tracker-dev.sthomas.ch` (repo `std-dive-gas-tracker-web`) | `std-dive-gas-tracker.sthomas.ch` |

The gas tracker (module `std-dive-gas-tracker`) shares the namespace, the deploy
workflow and `std-dive-logger-secrets/jwt-public-key` (it only verifies dive-logger
tokens) and the Postgres Cluster `std-dive-logger-db`, in which it has its **own**
database `std_dive_gas_tracker` and role (`db/base/gas-tracker-database.yaml` +
`managed.roles` in `db/base/cluster.yaml`, password in Secret
`std-dive-gas-tracker-db-credentials`, created once by `db.yml`). So it also shares
the wait-for-db component and, in dev, the DR standby. Same hostname scheme: the
bare `std-dive-gas-tracker[-dev]` host is its web app, `ws.` its API.

**First gas-tracker deploy to an environment, in this order** — the deploy workflow
rolls it out together with the dive-logger services, so a missing prerequisite
fails that whole job:
1. `db.yml` for the environment, with a tag that contains `db/base/gas-tracker-database.yaml`
   (creates the role, its Secret `std-dive-gas-tracker-db-credentials` and the database inside
   the existing `std-dive-logger-db` — no new instance, the dive logger's data is untouched);
2. the `*.std-dive-gas-tracker[-dev].sthomas.ch` names on the Traefik listener cert (homelab-infra
   `gateway-certs.yaml`, already listed there) — delegate first: one new acme-dns account shared
   by both zones, CNAMEs `_acme-challenge.std-dive-gas-tracker[-dev].sthomas.ch` to it, merged
   into `ACME_DNS_JSON`; only then push homelab-infra (its push to main deploys);
3. then the app deploy. Backups: dev's DR standby replicates the whole instance, so the gas
   database comes along; a `pg_dump` taken from it must name `std_dive_gas_tracker` too
   (a dump is per database). Prod has no standby yet, for either app.

### Hostname scheme

The readable scheme is **the bare project host is the app, services hang off it
as subdomains**: `std-dive-logger[-dev].sthomas.ch` is the web frontend, and
`ws.` / `importer.` / `autocomplete.` in front of it are the three public
backends. `ws.` is the exact replacement for the bare host, which used to point
at `ws` and is the one hostname this scheme took away from the backend.

The older flat names (`std-dive-logger-importer[-dev]`,
`std-dive-logger-autocomplete[-dev]`, `std-dive-logger-web[-dev]`) are kept as
working aliases — each HTTPRoute simply lists both. Only the bare host moved.

**TLS caveat:** the flat names are one label deep and are covered by the cluster
`*.sthomas.ch` wildcard cert. The new `ws.` / `importer.` / `autocomplete.`
names are **two** labels deep, and a wildcard matches exactly one label — so
they need a `*.std-dive-logger.sthomas.ch` / `*.std-dive-logger-dev.sthomas.ch`
cert — and `ws.std-dive-gas-tracker[-dev]` a `*.std-dive-gas-tracker.sthomas.ch` /
`*.std-dive-gas-tracker-dev.sthomas.ch` one — (or per-host certs) on the Traefik `websecure` listener before they serve
HTTPS. That lives in `homelab-infra`, not here.

Frontend CORS: because the frontend answers on two hostnames, both are real
browser `Origin` values, so `EXTRA_CORS_URLS` in each overlay lists both — `ws`,
`import-ws` and `autocomplete` all read it.

Each module's dev overlay patches its base (prod) hostnames **positionally**
(`/spec/hostnames/0`, `/1`) — keep the patch indices in step with the base
HTTPRoutes' own ordering. `analytics` and every Deployment also gets a
`wait-for-db` initContainer so a fresh namespace doesn't crash-loop while CNPG
initialises.

## Manifest ownership

Each Java application owns its Kubernetes resources under
`std-dive-logger-backend/<module>/manifests/`:

- `base/`: Deployment, Service and HTTPRoute (where applicable), plus the module's
  `conf/dev` ConfigMap. Analytics also owns its private Tailnet sidecars and PVC.
- `dev/`: base plus development resource limits and hostnames.
- `prod/`: base with production defaults.
- Analytics `setup/`: TLS certificate reconciled by the setup workflow;
  `bootstrap/dev/`: administrator-applied certificate RBAC, kept out of app deploys.

`deploy/dev` and `deploy/prod` compose the matching module overlays with the shared
namespace, environment values and `deploy/components/wait-for-db` policy. The
GitHub deployment workflow continues to use these top-level entry points. There
are no duplicate module Deployment/Service/HTTPRoute definitions under `deploy/`.
The old module `manifests/dev` nginx ingress and ExternalName files are retired.

## Config model

The jib images set `SPRING_CONFIG_LOCATION=/config/` but do **not** bake a config
file (the `-Dconfig.*` build args are dead — nothing in the poms reads them).
Legacy docker-compose mounted `config/<svc>/application.properties`; here that
file is a **ConfigMap** generated directly from each Maven module's `conf/dev/` directory.
Each directory owns a small `kustomization.yaml`; its module's `manifests/base` includes it.
There is no copied configuration under `deploy/`. Edit `conf/dev` once for both overlays;
Kustomize hashes the contents and updates deployment references automatically.

The mounted file is fully templatized — every env-specific / secret value is
`${...}`, resolved from **environment variables** at container start:

- DB: `SPRING_DATASOURCE_URL/USERNAME/PASSWORD` ← CNPG's `std-dive-logger-db-app`
- `std-dive-logger-secrets` (kube-secret, from GH env secrets + variables) —
  access-token Ed25519 key pair (`JWT_SIGNING_KEY` secret → `ws` only; `JWT_PUBLIC_KEY`
  secret → `ws` + `import-ws` + gas tracker; make one with `tools/generate-jwt-keys.sh`), refresh-token
  secret, R2 account/access/secret, email password, VAPID public/private key +
  subject (web push; `ws` only gets the public key, `analytics` gets all three).
  Only the private key is a real GH *secret* (masked); the public key and
  subject aren't sensitive, so they're GH *variables* instead — still not
  committed anywhere, but visible/inspectable and rotatable without a release.
- non-secret env-specific: `std-dive-logger-env` ConfigMap (per overlay) —
  frontend URL, CORS, R2 bucket + base-url, email address + host

The same image serves dev and prod — only the env-var values differ. Most of
these are explicit `${VAR}` placeholders in the baked properties file; the
VAPID trio is the one exception — it relies on Spring's relaxed env-var
binding straight onto `ch.sthomas.stddivelogger.push.vapid.*` (env var
`CH_STHOMAS_STDDIVELOGGER_PUSH_VAPID_...`), same as the feign autocomplete URL
— so it needs no properties-file entry at all.

## Kept dive files volume

Accounts that opt in keep their uploaded dive files on one shared `local-path` volume that ws, import-ws and analytics mount at `/data/import-files`; `deploy/base/import-files-pvc.yaml` is part of both overlays, so a deploy creates it in that namespace and never removes it again (kube-deploy only applies, it never prunes) - to create it ahead of a deploy, `kubectl --context homelab -n std-dive-logger-dev apply -f deploy/base/import-files-pvc.yaml`.

## Workflows

- **`db.yml`** (manual) — provisions the CNPG Postgres+PostGIS Cluster for one
  env. Run once per env before the first deploy. The legacy DB is then replayed
  from a `pg_dump -n public` (see the migration hand-off / repo history).
- **`deploy.yml`** — auto-deploys **dev** after *Build and push to Image
  Registry* succeeds for a `v*` tag reachable from `main`; manual dispatch
  (`target` + `tag`) for prod or a redeploy. The dev job also reconciles the
  private analytics Tailnet key and TLS certificate before application rollout.
  Services roll out **one at a time** (`ws` first, order in the step's `ORDER`): the
  next one starts only once the previous one is ready and its old pod is gone, since
  five JVM pairs at once run the node out of memory. A failure stops there and leaves
  the remaining services on their old version. Dev and prod deploys take turns.
- **`mvn_docker_image.yml`** (existing) — builds the 4 Jib images on a `v*` tag.

See [Private analytics dashboard](analytics-dashboard.md) for the integrated dev
setup, one-time RBAC grant, required dev secrets and private URL.

See [Service memory investigation](memory-footprint.md) for measured memory costs
and the idle-memory changes.
