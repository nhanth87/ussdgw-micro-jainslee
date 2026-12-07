#!/usr/bin/env bash
# dist-package-script.sh — from an empty server to a complete USSD GW package, one command
#
# Fetches the newest pushed code of every source repo, builds what changed, installs it to
# ~/.m2 (JDK 25) and packages ussdgw into ./dist/ via build/package-dist.sh. Then checks
# that the package is made of exactly what was just built. Does NOT start the app.
#
# Usage:
#   ./dist-package-script.sh                    # workspace = $HOME/ussdgw-build
#   ./dist-package-script.sh /var/build/ussdgw  # custom workspace
#   ./dist-package-script.sh --fresh            # wipe workspace clones first
#   ./dist-package-script.sh --rebuild          # mvn install every repo, changed or not
#   ./dist-package-script.sh --clone-ussd       # clone ussd into workspace even if script lives in a checkout
#   ./dist-package-script.sh --help
#
# Env:
#   GIT_BASE     clone base (default https://github.com/nhanth87)
#   GIT_FALLBACK fallback org (default https://github.com/digicom-et, private: needs auth)
#   JAVA_HOME    must be JDK 25, or mise zulu-25 is auto-discovered
#   MVN_OPTS     extra Maven flags (default: -B -ntp)
#   SKIP_PULL=1  fetch nothing: build what is on disk
#   USSD_MIRROR_LEGACY=1  passed through to package-dist.sh → RestLink/Ussdgw
#
# Sources (newest commit of each branch):
#   1) sctp       master            → org.mobicents.protocols.sctp:sctp-*
#   2) jss7       j25               → org.restcomm.protocols.ss7.* (+ ss7-config)
#   3) jain-slee  micro-jainslee-2  → com.microjainslee:* (core, adapter-quarkus, ra-*)
#   4) ussdgw     this checkout, fast-forwarded to its upstream when it has no local changes
#                 (the script restarts itself if that moved it); or a clone with --clone-ussd
#
# Versions are read from the fetched poms, never written here. The chain must agree:
#   ussdgw pom  microjainslee.version == jain-slee version
#   ussdgw pom  sctp.version          == sctp version
#   ra-jss7     ss7.version           == jss7 version
# A mismatch stops the build with the line to fix; a package of mixed versions is not built.
#
# A repo is rebuilt when its commit differs from the one this workspace built last
# (<workspace>/.built/<repo>), when its artifacts are missing from ~/.m2, when a repo it
# depends on was rebuilt, or with --rebuild. ussdgw is always packaged.
#
# Private repos need GitHub auth (GH_TOKEN, gh auth, or SSH via GIT_BASE=git@github.com:<org>).
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT_PATH="${SCRIPT_DIR}/$(basename "${BASH_SOURCE[0]}")"
ORIGINAL_ARGS=("$@")
GIT_BASE="${GIT_BASE:-https://github.com/nhanth87}"
GIT_FALLBACK="${GIT_FALLBACK:-https://github.com/digicom-et}"
MVN_OPTS="${MVN_OPTS:--B -ntp}"
WORKSPACE="${HOME}/ussdgw-build"
FRESH=0
REBUILD=0
FORCE_CLONE_USSD=0

usage() {
  sed -n '2,39p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

log()  { printf '[%s] %s\n' "$(date '+%H:%M:%S')" "$*"; }
die()  { printf 'error: %s\n' "$*" >&2; exit 1; }
warn() { printf 'warn: %s\n' "$*" >&2; }

while [[ $# -gt 0 ]]; do
  case "$1" in
    -h|--help) usage ;;
    --fresh) FRESH=1; shift ;;
    --rebuild) REBUILD=1; shift ;;
    --clone-ussd) FORCE_CLONE_USSD=1; shift ;;
    --*) die "unknown flag: $1 (try --help)" ;;
    *)
      WORKSPACE="$1"
      shift
      ;;
  esac
done

command -v git >/dev/null 2>&1 || die "git not found on PATH"

# ── this checkout first: the newest script must be the one that runs ─────────────────
# Prefer the checkout that contains this script when packaging USSD (lab / existing clone).
USSD_DIR=""
if [[ "${FORCE_CLONE_USSD}" -eq 0 && -x "${SCRIPT_DIR}/build/package-dist.sh" ]]; then
  USSD_DIR="${SCRIPT_DIR}"
fi

update_own_checkout() {
  local dir="$1" upstream remote branch before after
  [[ -d "${dir}/.git" || -f "${dir}/.git" ]] || { warn "${dir} is not a git checkout — packaging it as it is"; return 0; }
  if ! git -C "${dir}" diff --quiet || ! git -C "${dir}" diff --cached --quiet; then
    warn "ussdgw checkout has local changes — packaging the working tree as it is, nothing fetched for it"
    return 0
  fi
  upstream="$(git -C "${dir}" rev-parse --abbrev-ref --symbolic-full-name '@{u}' 2>/dev/null || true)"
  if [[ -z "${upstream}" ]]; then
    warn "ussdgw checkout has no upstream branch — packaging $(git -C "${dir}" rev-parse --short HEAD) as it is"
    return 0
  fi
  remote="${upstream%%/*}"
  branch="${upstream#*/}"
  before="$(git -C "${dir}" rev-parse HEAD)"
  git -C "${dir}" fetch --prune "${remote}" "${branch}" \
    || die "cannot fetch ${upstream} for ussdgw (offline? run with SKIP_PULL=1 to build what is on disk)"
  git -C "${dir}" merge --ff-only FETCH_HEAD >/dev/null \
    || die "ussdgw checkout has commits ${upstream} does not have — push or rebase them, or run with SKIP_PULL=1"
  after="$(git -C "${dir}" rev-parse HEAD)"
  if [[ "${before}" != "${after}" ]]; then
    printf '[%s] ussdgw fast-forwarded %s → %s; restarting with the new script\n' \
      "$(date '+%H:%M:%S')" "${before:0:9}" "${after:0:9}"
    USSD_SELF_UPDATED=1 exec "${SCRIPT_PATH}" "${ORIGINAL_ARGS[@]}"
  fi
}

if [[ -n "${USSD_DIR}" && "${SKIP_PULL:-0}" != "1" && "${USSD_SELF_UPDATED:-0}" != "1" ]]; then
  update_own_checkout "${USSD_DIR}"
fi

mkdir -p "${WORKSPACE}"
WORKSPACE="$(cd "${WORKSPACE}" && pwd)"
LOG_DIR="${WORKSPACE}/logs"
STAMP_DIR="${WORKSPACE}/.built"
mkdir -p "${LOG_DIR}" "${STAMP_DIR}"
RUN_ID="$(date '+%Y%m%d-%H%M%S')"
LOG_FILE="${LOG_DIR}/dist-package-${RUN_ID}.log"
exec > >(tee -a "${LOG_FILE}") 2>&1

log "workspace=${WORKSPACE}"
log "log=${LOG_FILE}"
log "GIT_BASE=${GIT_BASE}"
log "GIT_FALLBACK=${GIT_FALLBACK}"
[[ -n "${USSD_DIR}" ]] && log "using script-local ussdgw: ${USSD_DIR}"

resolve_java25() {
  local cand ver
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
    ver="$("${JAVA_HOME}/bin/java" -version 2>&1 | head -1 || true)"
    if echo "${ver}" | grep -qF 'version "25'; then
      return 0
    fi
    warn "ignoring non-JDK-25 JAVA_HOME=${JAVA_HOME} (${ver})"
  fi
  if command -v mise >/dev/null 2>&1; then
    local mise_home
    mise_home="$(mise where java@zulu-25 2>/dev/null || mise where java@25 2>/dev/null || true)"
    if [[ -n "${mise_home}" && -x "${mise_home}/bin/java" ]]; then
      export JAVA_HOME="${mise_home}"
      return 0
    fi
  fi
  for cand in \
    "${HOME}/.local/share/mise/installs/java/zulu-25" \
    "${HOME}/.local/share/mise/installs/java/25" \
    /usr/lib/jvm/zulu-25 \
    /usr/lib/jvm/java-25-openjdk \
    /usr/lib/jvm/java-25; do
    if [[ -x "${cand}/bin/java" ]]; then
      export JAVA_HOME="${cand}"
      return 0
    fi
  done
  return 1
}

if ! resolve_java25; then
  die "JDK 25 required. Install mise zulu-25 or set JAVA_HOME to a JDK 25. Do NOT use java-8."
fi
export PATH="${JAVA_HOME}/bin:${PATH}"
JAVA_VER="$("${JAVA_HOME}/bin/java" -version 2>&1 | head -1 || true)"
echo "${JAVA_VER}" | grep -qF 'version "25' \
  || die "JAVA_HOME must be JDK 25, got: ${JAVA_VER}"
command -v mvn >/dev/null 2>&1 || die "mvn not found on PATH (need Maven 3.9+)"
log "JAVA_HOME=${JAVA_HOME} (${JAVA_VER})"
log "mvn=$(mvn -v 2>&1 | head -1)"

# name|branch|dir_under_workspace
REPOS=(
  "sctp|master|sctp"
  "jss7|j25|jss7"
  "jain-slee|micro-jainslee-2|jain-slee"
)

git_url() {
  local base="$1" repo="$2"
  if [[ "${base}" == git@* ]]; then
    printf '%s/%s.git\n' "${base}" "${repo}"
  else
    printf '%s/%s.git\n' "${base%/}" "${repo}"
  fi
}

clone_with_fallback() {
  local repo="$1" branch="$2" path="$3"
  local url
  url="$(git_url "${GIT_BASE}" "${repo}")"
  log "clone: ${url} → ${path} (${branch})"
  if git clone --branch "${branch}" --single-branch "${url}" "${path}"; then
    return 0
  fi
  warn "${GIT_BASE}/${repo} clone failed; trying ${GIT_FALLBACK}"
  url="$(git_url "${GIT_FALLBACK}" "${repo}")"
  git clone --branch "${branch}" --single-branch "${url}" "${path}" \
    || die "clone failed for ${repo} from both ${GIT_BASE} and ${GIT_FALLBACK}"
}

# Bring a workspace clone to the newest commit of its branch. A clone that cannot be
# fast-forwarded is an error, not a warning: building it would quietly package old code.
ensure_repo() {
  local repo="$1" branch="$2" dir="$3"
  local path="${WORKSPACE}/${dir}"

  if [[ "${FRESH}" -eq 1 && -e "${path}" ]]; then
    log "fresh: removing ${path}"
    rm -rf "${path}"
  fi

  if [[ -d "${path}/.git" ]]; then
    if [[ "${SKIP_PULL:-0}" == "1" ]]; then
      log "exists: ${path} @ $(git -C "${path}" rev-parse --short HEAD) (SKIP_PULL=1, not fetched)"
      return 0
    fi
    git -C "${path}" fetch --prune origin "${branch}" \
      || die "cannot fetch ${repo} ${branch} (offline? run with SKIP_PULL=1 to build what is on disk)"
    git -C "${path}" checkout -q "${branch}"
    git -C "${path}" merge --ff-only FETCH_HEAD >/dev/null \
      || die "${path} cannot be fast-forwarded to origin/${branch} (local commits or changes) — fix it or run with --fresh"
    log "up to date: ${repo} ${branch} @ $(git -C "${path}" rev-parse --short HEAD)"
  else
    clone_with_fallback "${repo}" "${branch}" "${path}"
    log "cloned: ${repo} ${branch} @ $(git -C "${path}" rev-parse --short HEAD)"
  fi
}

for entry in "${REPOS[@]}"; do
  IFS='|' read -r repo branch dir <<<"${entry}"
  ensure_repo "${repo}" "${branch}" "${dir}"
done

ensure_ussd_repo() {
  local path="${WORKSPACE}/ussdgw"
  if [[ "${FRESH}" -eq 1 && -e "${path}" && "${FORCE_CLONE_USSD}" -eq 1 ]]; then
    rm -rf "${path}"
  fi
  if [[ -d "${path}/.git" ]]; then
    if [[ "${SKIP_PULL:-0}" != "1" ]]; then
      local branch
      branch="$(git -C "${path}" rev-parse --abbrev-ref HEAD)"
      git -C "${path}" fetch --prune origin "${branch}" \
        || die "cannot fetch ussdgw ${branch} (offline? run with SKIP_PULL=1)"
      git -C "${path}" merge --ff-only FETCH_HEAD >/dev/null \
        || die "${path} cannot be fast-forwarded to origin/${branch} — fix it or run with --fresh --clone-ussd"
    fi
    log "exists: ${path} @ $(git -C "${path}" rev-parse --short HEAD)"
    return 0
  fi
  local candidates=("ussdgw-micro-jainslee|main" "ussdgw|main" "ussdgw-jainslee|main" "ussdgw|master" "ussdgw-jainslee|master")
  local entry repo branch url
  for entry in "${candidates[@]}"; do
    IFS='|' read -r repo branch <<<"${entry}"
    url="$(git_url "${GIT_BASE}" "${repo}")"
    log "try clone ussd: ${url} (${branch})"
    if git clone --branch "${branch}" --single-branch "${url}" "${path}" 2>/dev/null; then
      return 0
    fi
    url="$(git_url "${GIT_FALLBACK}" "${repo}")"
    log "try clone ussd fallback: ${url} (${branch})"
    if git clone --branch "${branch}" --single-branch "${url}" "${path}" 2>/dev/null; then
      return 0
    fi
  done
  die "could not clone the ussd gateway from ${GIT_BASE} or ${GIT_FALLBACK}"
}

if [[ -z "${USSD_DIR}" ]]; then
  ensure_ussd_repo
  USSD_DIR="${WORKSPACE}/ussdgw"
fi
[[ -x "${USSD_DIR}/build/package-dist.sh" ]] \
  || die "missing ${USSD_DIR}/build/package-dist.sh"

resolve_maven_root() {
  local root="$1"
  if [[ -f "${root}/pom.xml" ]]; then
    printf '%s\n' "${root}"
  elif [[ -f "${root}/jain-slee/pom.xml" ]]; then
    printf '%s\n' "${root}/jain-slee"
  else
    die "no pom.xml under ${root}"
  fi
}

SCTP_ROOT="$(resolve_maven_root "${WORKSPACE}/sctp")"
JSS7_ROOT="$(resolve_maven_root "${WORKSPACE}/jss7")"
JAIN_ROOT="$(resolve_maven_root "${WORKSPACE}/jain-slee")"

# ── versions: read from the fetched poms, and they must agree ─────────────────────────
# The project's own <version>: the first one outside the <parent> block.
pom_version() {
  awk '/<parent>/{p=1} /<\/parent>/{p=0; next}
       !p && match($0, /<version>[^<]+<\/version>/) { print substr($0, RSTART+9, RLENGTH-19); exit }' "$1"
}
pom_prop() {
  awk -v k="$2" '{ if (match($0, "<" k ">[^<]+</" k ">")) { s=substr($0, RSTART, RLENGTH); gsub("<[^>]+>", "", s); print s; exit } }' "$1"
}

SCTP_VERSION="$(pom_version "${SCTP_ROOT}/pom.xml")"
JSS7_VERSION="$(pom_version "${JSS7_ROOT}/pom.xml")"
MJ_VERSION="$(pom_version "${JAIN_ROOT}/pom.xml")"
[[ -n "${SCTP_VERSION}" && -n "${JSS7_VERSION}" && -n "${MJ_VERSION}" ]] \
  || die "cannot read a version (sctp='${SCTP_VERSION}' jss7='${JSS7_VERSION}' jain-slee='${MJ_VERSION}')"
RA_SS7_VERSION="$(pom_prop "${JAIN_ROOT}/vendor-ras/ra-jss7/pom.xml" ss7.version)"
USSD_MJ_VERSION="$(pom_prop "${USSD_DIR}/pom.xml" microjainslee.version)"
USSD_SCTP_VERSION="$(pom_prop "${USSD_DIR}/pom.xml" sctp.version)"
log "versions: sctp ${SCTP_VERSION} · jss7 ${JSS7_VERSION} · micro-jainslee ${MJ_VERSION}"

[[ "${RA_SS7_VERSION}" == "${JSS7_VERSION}" ]] \
  || die "jain-slee ra-jss7 wants jSS7 ${RA_SS7_VERSION} (ss7.version) but jss7 j25 is ${JSS7_VERSION} — the two branches are out of step"
[[ "${USSD_MJ_VERSION}" == "${MJ_VERSION}" ]] \
  || die "ussdgw pom.xml has microjainslee.version=${USSD_MJ_VERSION} but jain-slee micro-jainslee-2 is ${MJ_VERSION} — set it to ${MJ_VERSION}"
[[ "${USSD_SCTP_VERSION}" == "${SCTP_VERSION}" ]] \
  || die "ussdgw pom.xml has sctp.version=${USSD_SCTP_VERSION} but sctp master is ${SCTP_VERSION} — set it to ${SCTP_VERSION}"

# ── build what changed ────────────────────────────────────────────────────────────────
m2_has() {
  local g="$1" a="$2" v="$3"
  local path="${HOME}/.m2/repository/$(echo "${g}" | tr '.' '/')/${a}/${v}"
  [[ -f "${path}/${a}-${v}.jar" || -f "${path}/${a}-${v}.pom" ]]
}

head_of() { git -C "$1" rev-parse HEAD 2>/dev/null || echo "no-git"; }

# need_build <name> <root> <upstream-rebuilt 0|1> <g:a:v>...
need_build() {
  local name="$1" root="$2" upstream="$3"
  shift 3
  if [[ "${REBUILD}" -eq 1 ]]; then
    log "build ${name}: --rebuild"
    return 0
  fi
  if [[ "${upstream}" -eq 1 ]]; then
    log "build ${name}: a repo it depends on was rebuilt"
    return 0
  fi
  local built="" head ga g a v
  head="$(head_of "${root}")"
  [[ -f "${STAMP_DIR}/${name}" ]] && built="$(cut -d' ' -f1 "${STAMP_DIR}/${name}")"
  if [[ "${built}" != "${head}" ]]; then
    log "build ${name}: commit ${head:0:9} was not built in this workspace yet (last: ${built:0:9})"
    return 0
  fi
  if ! git -C "${root}" diff --quiet 2>/dev/null; then
    log "build ${name}: the clone has local changes"
    return 0
  fi
  for ga in "$@"; do
    IFS=':' read -r g a v <<<"${ga}"
    if ! m2_has "${g}" "${a}" "${v}"; then
      log "build ${name}: ~/.m2 has no ${ga}"
      return 0
    fi
  done
  log "skip ${name}: ${head:0:9} already built and installed (--rebuild forces)"
  return 1
}

stamp() { printf '%s %s\n' "$(head_of "$2")" "$3" > "${STAMP_DIR}/$1"; }

mvn_install() {
  local label="$1" dir="$2"
  shift 2
  log "═══ mvn install: ${label} (${dir}) ═══"
  (
    cd "${dir}"
    # stdin from /dev/null: Maven must not eat the rest of a script this one is piped from.
    # shellcheck disable=SC2086
    mvn ${MVN_OPTS} clean install -DskipTests "$@" < /dev/null
  )
}

# Install one pom without its modules (-N), so a reactor that needs it can be read.
mvn_install_pom() {
  local label="$1" dir="$2"
  shift 2
  log "═══ mvn install: ${label} ═══"
  # shellcheck disable=SC2086
  ( cd "${dir}" && mvn ${MVN_OPTS} -N install -DskipTests "$@" < /dev/null )
}

REBUILT_SCTP=0
REBUILT_JSS7=0
REBUILT_JAIN=0

if need_build sctp "${SCTP_ROOT}" 0 \
  "org.mobicents.protocols.sctp:sctp-impl:${SCTP_VERSION}" \
  "org.mobicents.protocols.sctp:sctp-api:${SCTP_VERSION}"; then
  mvn_install "sctp ${SCTP_VERSION}" "${SCTP_ROOT}"
  stamp sctp "${SCTP_ROOT}" "${SCTP_VERSION}"
  REBUILT_SCTP=1
fi

# jss7 and ra-jss7 declare their own sctp.version; pass the one just built so they can
# never resolve an sctp this chain did not build.
if need_build jss7 "${JSS7_ROOT}" "${REBUILT_SCTP}" \
  "org.restcomm.protocols.ss7.config:ss7-config:${JSS7_VERSION}" \
  "org.restcomm.protocols.ss7.map:map-impl:${JSS7_VERSION}"; then
  # Leaf modules (asn-api, ...) resolve ss7-parent from ~/.m2, not from the tree: after a
  # version change the reactor cannot even be read until the root pom is installed.
  mvn_install_pom "jss7 parent pom" "${JSS7_ROOT}" -Dsctp.version="${SCTP_VERSION}"
  mvn_install "jss7 ${JSS7_VERSION}" "${JSS7_ROOT}" -Dmaven.test.skip=true -Dsctp.version="${SCTP_VERSION}"
  stamp jss7 "${JSS7_ROOT}" "${JSS7_VERSION}"
  REBUILT_JSS7=1
fi

if need_build jain-slee "${JAIN_ROOT}" "${REBUILT_JSS7}" \
  "com.microjainslee:jainslee-core:${MJ_VERSION}" \
  "com.microjainslee:ra-jss7:${MJ_VERSION}" \
  "com.microjainslee:ra-http-server:${MJ_VERSION}" \
  "com.microjainslee:adapter-quarkus:${MJ_VERSION}"; then
  # The RAs import the BOM (jainslee-pom): on an empty ~/.m2 Maven cannot read the reactor
  # until the BOM and the root pom are installed.
  mvn_install_pom "jain-slee BOM (jainslee-pom)" "${JAIN_ROOT}/jainslee-pom"
  mvn_install_pom "jain-slee parent pom" "${JAIN_ROOT}"
  mvn_install "jain-slee (micro-jainslee ${MJ_VERSION})" "${JAIN_ROOT}" -Dsctp.version="${SCTP_VERSION}"
  stamp jain-slee "${JAIN_ROOT}" "${MJ_VERSION}"
  REBUILT_JAIN=1
fi

log "═══ package-dist: ${USSD_DIR} ═══"
(
  cd "${USSD_DIR}"
  export JAVA_HOME PATH
  ./build/package-dist.sh < /dev/null
)

# ── the package must be complete, and made of what this run fetched and built ──────────
DIST_DIR="${USSD_DIR}/dist"
[[ -x "${DIST_DIR}/run.sh" ]] || die "package incomplete: ${DIST_DIR}/run.sh missing"
[[ -f "${DIST_DIR}/quarkus-run.jar" ]] || die "package incomplete: quarkus-run.jar missing"
[[ -f "${DIST_DIR}/ussdgw-app.jar" ]] || die "package incomplete: ussdgw-app.jar missing"

# dist/lib/main/<groupId>.<artifactId>-<version>.jar must be byte-identical to ~/.m2.
verify_dist_jar() {
  local g="$1" a="$2" v="$3"
  local in_dist="${DIST_DIR}/lib/main/${g}.${a}-${v}.jar"
  local in_m2="${HOME}/.m2/repository/$(echo "${g}" | tr '.' '/')/${a}/${v}/${a}-${v}.jar"
  [[ -f "${in_dist}" ]] || die "package incomplete: lib/main/${g}.${a}-${v}.jar missing (the package was built against another version)"
  cmp -s "${in_dist}" "${in_m2}" || die "lib/main/${g}.${a}-${v}.jar differs from ~/.m2 — the package does not contain what was just built"
}
verify_dist_jar org.mobicents.protocols.sctp sctp-impl "${SCTP_VERSION}"
verify_dist_jar org.restcomm.protocols.ss7.tcap tcap-impl "${JSS7_VERSION}"
verify_dist_jar org.restcomm.protocols.ss7.map map-impl "${JSS7_VERSION}"
verify_dist_jar org.restcomm.protocols.ss7.config ss7-config "${JSS7_VERSION}"
verify_dist_jar com.microjainslee jainslee-core "${MJ_VERSION}"
verify_dist_jar com.microjainslee ra-jss7 "${MJ_VERSION}"
stale="$(find "${DIST_DIR}/lib/main" -maxdepth 1 -type f \
          \( -name 'com.microjainslee.*' -o -name 'org.restcomm.protocols.ss7.*' -o -name 'org.mobicents.protocols.sctp.*' \) \
          ! -name "*-${MJ_VERSION}.jar" ! -name "*-${JSS7_VERSION}.jar" ! -name "*-${SCTP_VERSION}.jar" | sort)"
[[ -z "${stale}" ]] || die "lib/main carries jars of another version:
${stale}"
log "verified: lib/main holds sctp ${SCTP_VERSION}, jss7 ${JSS7_VERSION}, micro-jainslee ${MJ_VERSION} only, identical to ~/.m2"

describe() { # name root rebuilt-flag
  printf '  %-10s %s  %s%s\n' "$1" "$(head_of "$2" | cut -c1-12)" \
    "$(git -C "$2" log -1 --format=%s 2>/dev/null | cut -c1-70)" \
    "$([[ "$3" -eq 1 ]] && echo '  [built in this run]')"
}
BUILD_INFO="${LOG_DIR}/build-info-${RUN_ID}.txt"
{
  echo "USSD GW package ${RUN_ID}"
  echo "versions: sctp ${SCTP_VERSION} · jss7 ${JSS7_VERSION} · micro-jainslee ${MJ_VERSION}"
  describe sctp "${SCTP_ROOT}" "${REBUILT_SCTP}"
  describe jss7 "${JSS7_ROOT}" "${REBUILT_JSS7}"
  describe jain-slee "${JAIN_ROOT}" "${REBUILT_JAIN}"
  describe ussdgw "${USSD_DIR}" 1
  if ! git -C "${USSD_DIR}" diff --quiet 2>/dev/null; then
    echo "  ussdgw was packaged WITH LOCAL CHANGES (not a pushed commit)"
  fi
} > "${BUILD_INFO}"

echo
log "DONE — USSD GW dist ready (not started)."
cat "${BUILD_INFO}"
echo "  dist:     ${DIST_DIR}"
echo "  start:    cd ${DIST_DIR} && ./run.sh"
echo "  log:      ${LOG_FILE}"
echo "  info:     ${BUILD_INFO}"
echo "  workspace:${WORKSPACE}"
echo
echo "Ship only dist/ to the server (or RestLink/Ussdgw with USSD_MIRROR_LEGACY=1)."
