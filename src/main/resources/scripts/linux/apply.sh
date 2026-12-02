# ---------------------------------------------------------------------------
# Guest OS Updates - Linux apply job. Installs pending updates and optionally
# schedules a reboot. Variables supplied by the header:
#   GOU_SECURITY_ONLY  1 = security updates only
#   GOU_EXCLUDES       space separated package names/globs to leave alone
#   GOU_PACKAGES       space separated packages to update (empty = everything eligible)
#   GOU_REBOOT         never | ifRequired | always
# ---------------------------------------------------------------------------
GOU_APPLY_LOG="$GOU_TMP/apply.log"
: > "$GOU_APPLY_LOG"

gou_run() {
	echo "+ $*" >> "$GOU_APPLY_LOG"
	"$@" >> "$GOU_APPLY_LOG" 2>&1
}

gou_is_excluded() {
	local p="$1" e
	for e in ${GOU_EXCLUDES:-}; do
		# shellcheck disable=SC2254
		case "$p" in $e) return 0 ;; esac
	done
	return 1
}

gou_apply() {
	local pm rc=0 targets="" held="" locked="" reboot_required=false reboot_scheduled=false error="" success=true
	pm="$(gou_detect_pm)"

	if [ "$pm" = "unsupported" ]; then
		error="No supported package manager found (apt, dnf, yum or zypper)."
		rc=1
	fi

	# Resolve the explicit target list (selected packages, or security-only on apt).
	if [ $rc -eq 0 ]; then
		if [ -n "${GOU_PACKAGES:-}" ]; then
			for p in $GOU_PACKAGES; do gou_is_excluded "$p" || targets="$targets $p"; done
			[ -z "$targets" ] && echo "All selected packages are excluded." >> "$GOU_APPLY_LOG"
		elif [ "${GOU_SECURITY_ONLY:-0}" = "1" ] && [ "$pm" = "apt" ]; then
			gou_list_pending apt "$GOU_TMP/pending.tsv" || true
			while IFS="$(printf '\t')" read -r name _cur _avail _arch _repo sec; do
				[ "$sec" = "1" ] || continue
				gou_is_excluded "$name" || targets="$targets $name"
			done < "$GOU_TMP/pending.tsv"
			[ -z "$targets" ] && echo "No security updates pending." >> "$GOU_APPLY_LOG"
		fi
	fi

	local nothing_to_do=false
	if [ -n "${GOU_PACKAGES:-}" ] || { [ "${GOU_SECURITY_ONLY:-0}" = "1" ] && [ "$pm" = "apt" ]; }; then
		[ -z "$targets" ] && nothing_to_do=true
	fi

	if [ $rc -eq 0 ] && [ "$nothing_to_do" = false ]; then
		case "$pm" in
			apt)
				local apt_opts="-q -y -o DPkg::Lock::Timeout=600 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
				[ -z "${GOU_PACKAGES:-}" ] && [ "${GOU_SECURITY_ONLY:-0}" != "1" ] && \
					{ gou_run apt-get update -q -o DPkg::Lock::Timeout=600 || echo "apt-get update reported errors (continuing)" >> "$GOU_APPLY_LOG"; }
				# Hold excluded packages (that are not already held) so dependency resolution cannot pull them in.
				local already
				already="$(apt-mark showhold 2>/dev/null)"
				for e in ${GOU_EXCLUDES:-}; do
					for p in $(dpkg-query -W -f='${Package}\n' "$e" 2>/dev/null); do
						printf '%s\n' "$already" | grep -qx "$p" && continue
						gou_run apt-mark hold "$p" && held="$held $p"
					done
				done
				if [ -n "$targets" ]; then
					# shellcheck disable=SC2086
					gou_run apt-get $apt_opts install --only-upgrade $targets; rc=$?
				else
					gou_run apt-get $apt_opts upgrade --with-new-pkgs; rc=$?
				fi
				# shellcheck disable=SC2086
				[ -n "$held" ] && gou_run apt-mark unhold $held
				;;
			dnf|yum)
				set -- -y upgrade
				[ "${GOU_SECURITY_ONLY:-0}" = "1" ] && set -- "$@" --security
				for e in ${GOU_EXCLUDES:-}; do set -- "$@" "--exclude=$e"; done
				# shellcheck disable=SC2086
				[ -n "$targets" ] && set -- "$@" $targets
				gou_run "$pm" "$@"; rc=$?
				;;
			zypper)
				for e in ${GOU_EXCLUDES:-}; do gou_run zypper -n addlock "$e" && locked="$locked $e"; done
				local attempt=1
				while [ $attempt -le 2 ]; do
					if [ -n "$targets" ]; then
						# shellcheck disable=SC2086
						gou_run zypper -n --no-refresh update --auto-agree-with-licenses $targets; rc=$?
					elif [ "${GOU_SECURITY_ONLY:-0}" = "1" ]; then
						gou_run zypper -n patch --category security --auto-agree-with-licenses; rc=$?
					else
						gou_run zypper -n update --auto-agree-with-licenses; rc=$?
					fi
					# 103 = zypper updated itself and must run again.
					[ $rc -eq 103 ] || break
					attempt=$((attempt + 1))
				done
				for e in $locked; do gou_run zypper -n removelock "$e"; done
				# 100-106 are informational exit codes (e.g. 102 = reboot needed).
				[ $rc -ge 100 ] && [ $rc -le 106 ] && rc=0
				;;
		esac
	fi

	if [ $rc -ne 0 ]; then
		success=false
		[ -z "$error" ] && error="$pm exited with status $rc"
	fi

	# Collect the most useful error lines from the package manager output.
	grep -E '^(E:|Error|ERROR|error:|Problem|  - |Failed|Transaction check error|Cannot|No space|Could not|dpkg: error)' "$GOU_APPLY_LOG" \
		| tail -n 25 > "$GOU_TMP/errors.txt" 2>/dev/null || true

	[ "$pm" != "unsupported" ] && gou_reboot_required "$pm" && reboot_required=true

	if [ "$success" = true ]; then
		case "${GOU_REBOOT:-ifRequired}" in
			always) reboot_scheduled=pending ;;
			ifRequired) [ "$reboot_required" = true ] && reboot_scheduled=pending ;;
		esac
	fi
	if [ "$reboot_scheduled" = pending ]; then
		if shutdown -r +1 "Guest OS Updates: restarting to complete updates" >> "$GOU_APPLY_LOG" 2>&1; then
			reboot_scheduled=true
		else
			( sleep 60; reboot ) > /dev/null 2>&1 &
			reboot_scheduled=true
		fi
	fi

	tail -n 80 "$GOU_APPLY_LOG" > "$GOU_TMP/tail.txt"
	gou_write_result "$(printf '{"type":"apply","jobId":%s,"success":%s,"exitCode":%s,"error":%s,"packageManager":%s,"os":%s,"securityOnly":%s,"rebootPolicy":%s,"rebootRequired":%s,"rebootScheduled":%s,"errors":%s,"warnings":%s,"logTail":%s,"startedAt":%s,"finishedAt":%s}' \
		"$(gou_js "$GOU_JOB_ID")" "$success" "$rc" "$( [ -n "$error" ] && gou_js "$error" || printf null )" \
		"$(gou_js "$pm")" "$(gou_os_json)" "$( [ "${GOU_SECURITY_ONLY:-0}" = "1" ] && echo true || echo false )" \
		"$(gou_js "${GOU_REBOOT:-ifRequired}")" "$reboot_required" "$reboot_scheduled" \
		"$(gou_js_lines "$GOU_TMP/errors.txt")" "$(gou_js_lines "$GOU_WARNINGS")" \
		"$(gou_js "$(cat "$GOU_TMP/tail.txt")")" "$(gou_js "$GOU_STARTED")" "$(gou_js "$(gou_now)")")"
	cat "$GOU_APPLY_LOG"
}

gou_apply
