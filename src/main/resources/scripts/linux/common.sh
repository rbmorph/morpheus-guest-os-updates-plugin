# ---------------------------------------------------------------------------
# Guest OS Updates - shared Linux helpers.
# Prepended (after the generated variable header) to scan.sh / apply.sh.
# Runs as root in the background, detached from the SSH/agent session.
# Must stay POSIX-ish bash and depend only on coreutils, sed and awk.
# ---------------------------------------------------------------------------
set -u
set -f  # no pathname expansion: package globs in GOU_EXCLUDES must reach the package manager untouched
export LC_ALL=C LANG=C
export DEBIAN_FRONTEND=noninteractive
export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${PATH:-}"

GOU_RESULT="$GOU_STATE_DIR/$GOU_JOB_ID.json"
GOU_TMP="$(mktemp -d /tmp/gou.XXXXXX)"
trap 'rm -rf "$GOU_TMP"' EXIT
GOU_WARNINGS="$GOU_TMP/warnings.txt"
: > "$GOU_WARNINGS"

gou_now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
GOU_STARTED="$(gou_now)"

# Escape stdin for inclusion inside a JSON string (multi-line safe).
gou_json_escape() {
	tr -d '\000-\010\013\014\016-\037' \
		| sed -e 's/\r$//' -e 's/\\/\\\\/g' -e 's/"/\\"/g' -e 's/\t/\\t/g' \
		| sed -e ':a' -e 'N' -e '$!ba' -e 's/\n/\\n/g'
}

# Quote a single value as a JSON string.
gou_js() { printf '"%s"' "$(printf '%s' "${1:-}" | gou_json_escape)"; }

# Turn a file of lines into a JSON array of strings.
gou_js_lines() {
	local first=1 line
	printf '['
	if [ -f "$1" ]; then
		while IFS= read -r line || [ -n "$line" ]; do
			[ -z "$line" ] && continue
			[ $first -eq 1 ] || printf ','
			first=0
			gou_js "$line"
		done < "$1"
	fi
	printf ']'
}

gou_warn() { printf '%s\n' "$*" >> "$GOU_WARNINGS"; echo "WARN: $*"; }

# Atomically write the job result so the poller never reads a partial file.
gou_write_result() {
	printf '%s\n' "$1" > "$GOU_RESULT.tmp" && mv -f "$GOU_RESULT.tmp" "$GOU_RESULT"
}

gou_detect_pm() {
	if command -v apt-get >/dev/null 2>&1; then echo apt
	elif command -v dnf >/dev/null 2>&1; then echo dnf
	elif command -v yum >/dev/null 2>&1; then echo yum
	elif command -v zypper >/dev/null 2>&1; then echo zypper
	else echo unsupported
	fi
}

gou_os_json() {
	local id="" ver="" pretty=""
	if [ -r /etc/os-release ]; then
		id="$(. /etc/os-release; printf '%s' "${ID:-}")"
		ver="$(. /etc/os-release; printf '%s' "${VERSION_ID:-}")"
		pretty="$(. /etc/os-release; printf '%s' "${PRETTY_NAME:-}")"
	fi
	printf '{"id":%s,"version":%s,"name":%s,"kernel":%s,"arch":%s}' \
		"$(gou_js "$id")" "$(gou_js "$ver")" "$(gou_js "$pretty")" \
		"$(gou_js "$(uname -r)")" "$(gou_js "$(uname -m)")"
}

# Returns 0 when the machine needs a reboot to finish applying updates.
gou_reboot_required() {
	case "$1" in
		apt)
			[ -f /var/run/reboot-required ] && return 0
			return 1 ;;
		dnf|yum)
			if command -v needs-restarting >/dev/null 2>&1; then
				needs-restarting -r >/dev/null 2>&1
				[ $? -eq 1 ] && return 0
				return 1
			fi
			if [ "$1" = dnf ] && dnf needs-restarting --help >/dev/null 2>&1; then
				dnf needs-restarting -r >/dev/null 2>&1
				[ $? -eq 1 ] && return 0
				return 1
			fi
			local latest
			latest="$(rpm -q --last kernel-core kernel 2>/dev/null | grep -v 'not installed' | head -n 1 | awk '{print $1}' | sed -e 's/^kernel-core-//' -e 's/^kernel-//')"
			[ -n "$latest" ] && [ "$latest" != "$(uname -r)" ] && return 0
			return 1 ;;
		zypper)
			[ -f /run/reboot-needed ] && return 0
			zypper -n needs-rebooting >/dev/null 2>&1
			[ $? -eq 102 ] && return 0
			return 1 ;;
	esac
	return 1
}

# Build "name<TAB>current<TAB>available<TAB>arch<TAB>repo<TAB>security" rows of pending updates.
# Arguments: package manager, output file. Respects GOU_REFRESH.
gou_list_pending() {
	local pm="$1" out="$2" rc
	: > "$out"
	case "$pm" in
		apt)
			if [ "${GOU_REFRESH:-1}" = "1" ]; then
				apt-get update -q -o DPkg::Lock::Timeout=600 > "$GOU_TMP/refresh.log" 2>&1 \
					|| gou_warn "apt-get update reported errors: $(grep -E '^(E|W):' "$GOU_TMP/refresh.log" | tail -n 3 | tr '\n' ' ')"
			fi
			apt list --upgradable 2>/dev/null | awk '
				/\[upgradable from:/ {
					split($1, a, "/"); name = a[1]; repo = a[2]
					cur = $NF; sub(/\]$/, "", cur)
					sec = (repo ~ /-security/) ? 1 : 0
					printf "%s\t%s\t%s\t%s\t%s\t%d\n", name, cur, $2, $3, repo, sec
				}' > "$out"
			;;
		dnf|yum)
			if [ "${GOU_REFRESH:-1}" = "1" ]; then
				$pm -q makecache > "$GOU_TMP/refresh.log" 2>&1 \
					|| gou_warn "$pm makecache reported errors: $(tail -n 3 "$GOU_TMP/refresh.log" | tr '\n' ' ')"
			fi
			rpm -qa --qf '%{NAME}.%{ARCH}\t%{VERSION}-%{RELEASE}\n' > "$GOU_TMP/installed.tsv" 2>/dev/null
			$pm -q check-update > "$GOU_TMP/cu.txt" 2> "$GOU_TMP/cu.err"
			rc=$?
			if [ $rc -ne 0 ] && [ $rc -ne 100 ]; then
				echo "$pm check-update failed (exit $rc): $(tail -n 5 "$GOU_TMP/cu.err" | tr '\n' ' ')" > "$GOU_TMP/fatal.txt"
				return 1
			fi
			if [ "$pm" = dnf ]; then
				dnf -q updateinfo list --security --available > "$GOU_TMP/sec.txt" 2>/dev/null || true
			else
				yum -q updateinfo list security available > "$GOU_TMP/sec.txt" 2>/dev/null || true
			fi
			# check-update can wrap long names onto two lines; re-join them and stop at "Obsoleting".
			awk '
				/^Obsoleting/ || /^Security:/ { exit }
				NF == 0 { buf = ""; next }
				{
					line = buf $0; n = split(line, f, " ")
					if (n < 3) { buf = line " "; next }
					buf = ""
					if (f[1] ~ /\./) printf "%s\t%s\t%s\n", f[1], f[2], f[3]
				}' "$GOU_TMP/cu.txt" > "$GOU_TMP/cu.tsv"
			awk -F'\t' -v secfile="$GOU_TMP/sec.txt" '
				BEGIN {
					while ((getline l < secfile) > 0) {
						n = split(l, f, " "); if (n < 3) continue
						x = f[n]; arch = x; sub(/.*\./, "", arch)
						r = x; sub(/\.[^.]*$/, "", r); sub(/-[^-]*-[^-]*$/, "", r)
						sec[r "." arch] = 1
					}
				}
				FILENAME == ARGV[1] { inst[$1] = $2; next }
				{
					na = $1; arch = na; sub(/.*\./, "", arch); name = na; sub(/\.[^.]*$/, "", name)
					printf "%s\t%s\t%s\t%s\t%s\t%d\n", name, (na in inst ? inst[na] : ""), $2, arch, $3, (na in sec ? 1 : 0)
				}' "$GOU_TMP/installed.tsv" "$GOU_TMP/cu.tsv" > "$out"
			;;
		zypper)
			if [ "${GOU_REFRESH:-1}" = "1" ]; then
				zypper -n --quiet refresh > "$GOU_TMP/refresh.log" 2>&1 \
					|| gou_warn "zypper refresh reported errors: $(tail -n 3 "$GOU_TMP/refresh.log" | tr '\n' ' ')"
			fi
			zypper -n --no-refresh list-updates > "$GOU_TMP/lu.txt" 2> "$GOU_TMP/lu.err"
			rc=$?
			if [ $rc -ne 0 ] && [ $rc -lt 100 ]; then
				echo "zypper list-updates failed (exit $rc): $(tail -n 5 "$GOU_TMP/lu.err" | tr '\n' ' ')" > "$GOU_TMP/fatal.txt"
				return 1
			fi
			awk -F'|' '
				function trim(s) { gsub(/^[ \t]+|[ \t]+$/, "", s); return s }
				trim($1) == "v" && NF >= 6 {
					printf "%s\t%s\t%s\t%s\t%s\t0\n", trim($3), trim($4), trim($5), trim($6), trim($2)
				}' "$GOU_TMP/lu.txt" > "$out"
			;;
	esac
	return 0
}

# Convert the pending TSV to a JSON array.
gou_pending_json() {
	if [ ! -s "$1" ]; then printf '[]'; return; fi
	sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' "$1" | awk -F'\t' '
		BEGIN { printf "[" }
		{
			if (NR > 1) printf ","
			printf "{\"name\":\"%s\",\"current\":\"%s\",\"available\":\"%s\",\"arch\":\"%s\",\"repo\":\"%s\",\"security\":%s}", \
				$1, $2, $3, $4, $5, ($6 == "1" ? "true" : "false")
		}
		END { printf "]" }'
}

# zypper only reports security at the patch level.
gou_security_patch_count() {
	if [ "$1" = zypper ]; then
		zypper -n --no-refresh list-patches --category security 2>/dev/null | grep -cE '\|[[:space:]]*needed[[:space:]]*(\||$)' || true
	else
		echo 0
	fi
}
