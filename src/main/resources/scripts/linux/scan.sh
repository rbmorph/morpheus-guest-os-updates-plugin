# ---------------------------------------------------------------------------
# Guest OS Updates - Linux scan job. Lists pending package updates.
# ---------------------------------------------------------------------------
gou_scan() {
	local pm pkgs reboot=false error="" secpatches=0
	pm="$(gou_detect_pm)"
	pkgs="$GOU_TMP/pending.tsv"
	: > "$pkgs"

	if [ "$pm" = "unsupported" ]; then
		error="No supported package manager found (apt, dnf, yum or zypper)."
	elif ! gou_list_pending "$pm" "$pkgs"; then
		error="$(cat "$GOU_TMP/fatal.txt" 2>/dev/null)"
		[ -z "$error" ] && error="Unable to list pending updates."
	fi

	if [ -z "$error" ]; then
		gou_reboot_required "$pm" && reboot=true
		secpatches="$(gou_security_patch_count "$pm")"
	fi

	local success=true
	[ -n "$error" ] && success=false
	gou_write_result "$(printf '{"type":"scan","jobId":%s,"success":%s,"error":%s,"packageManager":%s,"hostname":%s,"os":%s,"packages":%s,"securityPatchCount":%s,"rebootRequired":%s,"warnings":%s,"startedAt":%s,"finishedAt":%s}' \
		"$(gou_js "$GOU_JOB_ID")" "$success" "$( [ -n "$error" ] && gou_js "$error" || printf null )" \
		"$(gou_js "$pm")" "$(gou_js "$(hostname 2>/dev/null)")" "$(gou_os_json)" \
		"$(gou_pending_json "$pkgs")" "${secpatches:-0}" "$reboot" "$(gou_js_lines "$GOU_WARNINGS")" \
		"$(gou_js "$GOU_STARTED")" "$(gou_js "$(gou_now)")")"
	echo "scan complete: $(wc -l < "$pkgs") pending update(s)"
}

gou_scan
