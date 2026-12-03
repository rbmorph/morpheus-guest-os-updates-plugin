package com.guestosupdates.ui

import com.guestosupdates.PluginSettings
import com.guestosupdates.engine.ComplianceView
import com.guestosupdates.engine.GroupMembership
import com.guestosupdates.engine.ServerDirectory
import com.guestosupdates.engine.SnapshotService
import com.guestosupdates.engine.UpdateEngine
import com.guestosupdates.exec.ResultParser
import com.guestosupdates.exec.ScriptLibrary
import com.guestosupdates.schedule.ScheduleCalculator
import com.guestosupdates.schedule.UpdateScheduler
import com.guestosupdates.store.UpdateStore
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.ComputeServer
import com.morpheusdata.model.Instance
import com.morpheusdata.model.Permission
import com.morpheusdata.model.User
import com.morpheusdata.views.HTMLResponse
import com.morpheusdata.views.JsonResponse
import com.morpheusdata.views.ViewModel
import com.morpheusdata.web.PluginController
import com.morpheusdata.web.Route
import groovy.json.JsonSlurper
import groovy.util.logging.Slf4j

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * JSON API used by the browser app, served under /plugin/guest-os-updates/...
 * Every route re-checks the "Guest OS Updates" role permission and scopes data to the caller's tenant.
 */
@Slf4j
class GuestOsUpdatesController implements PluginController {

	final Plugin plugin
	final MorpheusContext morpheus
	private final UiSupport ui
	private final UpdateEngine engine
	private final UpdateScheduler scheduler
	private final UpdateStore store
	private final ComplianceView view
	private final SnapshotService snapshots

	GuestOsUpdatesController(Plugin plugin, MorpheusContext morpheus, UiSupport ui, UpdateEngine engine, UpdateScheduler scheduler,
	                         ComplianceView view, SnapshotService snapshots) {
		this.plugin = plugin
		this.morpheus = morpheus
		this.ui = ui
		this.engine = engine
		this.scheduler = scheduler
		this.store = engine.store
		this.view = view
		this.snapshots = snapshots
	}

	@Override
	String getCode() { 'guest-os-updates-controller' }

	@Override
	String getName() { 'Guest OS Updates API' }

	@Override
	MorpheusContext getMorpheus() { morpheus }

	@Override
	Plugin getPlugin() { plugin }

	@Override
	List<Route> getRoutes() {
		List<Permission> read = [Permission.build(UiSupport.PERMISSION, [Permission.AccessType.read, Permission.AccessType.full])]
		List<Permission> full = [Permission.build(UiSupport.PERMISSION, [Permission.AccessType.full])]
		[
			Route.build('/guest-os-updates/dashboard', 'dashboard', read),
			Route.build('/guest-os-updates/api/summary', 'summary', read),
			Route.build('/guest-os-updates/api/server', 'serverDetail', read),
			Route.build('/guest-os-updates/api/history', 'history', read),
			Route.build('/guest-os-updates/api/trends', 'trends', read),
			Route.build('/guest-os-updates/api/run', 'runDetail', read),
			Route.build('/guest-os-updates/api/servers', 'availableServers', read),
			Route.build('/guest-os-updates/api/scan', 'scan', full),
			Route.build('/guest-os-updates/api/apply', 'apply', full),
			Route.build('/guest-os-updates/api/groups/save', 'saveGroup', full),
			Route.build('/guest-os-updates/api/groups/delete', 'deleteGroup', full),
			Route.build('/guest-os-updates/api/groups/run', 'runGroup', full),
			Route.build('/guest-os-updates/api/groups/scan', 'scanGroup', full)
		]
	}

	// ====================================================================== pages

	def dashboard(ViewModel<Map> model) {
		if(!UiSupport.canRead(model.user)) {
			return HTMLResponse.error('You do not have permission to view Guest OS Updates.', 403)
		}
		Map params = params(model)
		String mode = params.mode in ['server', 'instance'] ? params.mode as String : 'dashboard'
		Map context = [
			title    : 'Guest OS Updates',
			serverId : mode == 'server' ? ids(params.serverId).find() : null,
			serverIds: mode == 'instance' ? ids(params.serverIds) : [],
			instanceId: mode == 'instance' ? ids(params.instanceId).find() : null,
			embed    : truthy(params.embed)
		]
		return ui.renderApp(null, mode, context, UiSupport.canWrite(model.user), true)
	}

	// ====================================================================== read APIs

	def summary(ViewModel<Map> model) {
		guardRead(model) { User user, Map params ->
			Long accountId = user.account.id
			if(truthy(params.refresh)) {
				engine.servers.expire()
				engine.membership.expire()
			}
			List<Long> only = ids(params.serverIds)
			if(params.serverId) {
				only << (params.serverId as Long)
			}
			Long instanceId = ids(params.instanceId).find()
			if(instanceId != null) {
				// Instance tab: resolve the instance's servers here (after the page loaded), never for another tenant.
				Instance instance = morpheus.services.instance.get(instanceId)
				if(instance == null || (instance.account?.id != null && instance.account.id != accountId)) {
					return error(404, 'Instance not found')
				}
				only.addAll(engine.servers.serversForInstance(instance).collect { it.id })
				if(!only) {
					only << 0L // nothing to show; an empty list would mean "every server"
				}
			}
			Map built = view.build(accountId, only ?: null)
			List<Map> rows = built.rows as List<Map>
			PluginSettings s = built.settings as PluginSettings
			List<Map> groups = built.groups as List<Map>

			Map<Long, Map> rowById = rows.collectEntries { [(it.id): it] }
			Map membership = built.membership as Map
			List<Map> groupRows = only ? [] : groups.collect { Map g -> groupRow(g, rowById, membership) }
			Map insights = only ? null : [
				byOs           : ComplianceView.breakdown(rows) { it.osFamily as String },
				byCloud        : ComplianceView.breakdown(rows) { (it.cloud ?: 'No cloud') as String },
				byGroup        : ComplianceView.breakdown(rows) { (it.groupName ?: 'Not in a group') as String }.collect { Map b ->
					b + [groupId: rows.find { (it.groupName ?: 'Not in a group') == b.key }?.groupId ?: '_none']
				},
				securityBuckets: ComplianceView.securityBuckets(rows)
			]

			[
				success    : true,
				canWrite   : UiSupport.canWrite(user),
				settings   : s.toPublicMap(),
				stats      : ComplianceView.stats(rows),
				servers    : rows,
				groups     : groupRows,
				insights   : insights,
				activeRuns : engine.runs.values().findAll { (it.accountId ?: accountId) == accountId }.collect { runSummary(it) },
				timezones  : only ? null : commonTimezones(),
				serverTime : System.currentTimeMillis()
			]
		}
	}

	def trends(ViewModel<Map> model) {
		guardRead(model) { User user, Map params ->
			int days = PluginSettings.intVal(params.days, 90, 7, SnapshotService.RETENTION_DAYS)
			[success: true] + snapshots.trend(user.account.id, days)
		}
	}

	def serverDetail(ViewModel<Map> model) {
		guardRead(model) { User user, Map params ->
			Long accountId = user.account.id
			ComputeServer server = engine.servers.findForAccount(params.serverId as Long, accountId)
			if(server == null) {
				return error(404, 'Server not found')
			}
			PluginSettings s = engine.settings()
			Map status = store.getStatus(accountId, server.id) ?: [:]
			Map membership = engine.membership.resolve(accountId, store.listGroups(accountId), engine.servers.list(accountId))
			Map group = (membership.byServer as Map<Long, Map>)[server.id]
			[
				success : true,
				canWrite: UiSupport.canWrite(user),
				server  : view.serverRow(server, status, group, s, System.currentTimeMillis()) + [
					labels  : (membership.labelsByServer as Map)[server.id] ?: [],
					groupVia: group ? (membership.via as Map)[group.id as String]?.get(server.id) : null
				],
				packages: status.packages ?: [],
				packagesTruncated: status.packagesTruncated == true,
				warnings: status.warnings ?: [],
				lastApply: status.lastApply,
				kernel  : status.kernel,
				lastBoot: status.lastBoot,
				packageManager: status.packageManager,
				history : store.listHistory(accountId, 15, server.id).collect { Map h ->
					Map mine = (h.results ?: []).find { (it.serverId as Long) == server.id } as Map
					runSummary(h) + [result: mine]
				}
			]
		}
	}

	def history(ViewModel<Map> model) {
		guardRead(model) { User user, Map params ->
			Integer max = params.max ? Math.min(500, params.max as Integer) : 100
			List<Map> rows = store.listHistory(user.account.id, max, params.serverId ? params.serverId as Long : null, params.groupId as String)
			[success: true, history: rows.collect { runSummary(it) }]
		}
	}

	def runDetail(ViewModel<Map> model) {
		guardRead(model) { User user, Map params ->
			Map run = engine.runs.get(params.runId as String) ?: store.getHistory(user.account.id, params.runId as String)
			if(run == null || (run.accountId != null && (run.accountId as Long) != user.account.id)) {
				return error(404, 'Run not found')
			}
			[success: true, run: run]
		}
	}

	def availableServers(ViewModel<Map> model) {
		guardRead(model) { User user, Map params ->
			Long accountId = user.account.id
			List<ComputeServer> servers = engine.servers.list(accountId)
			// The group editor shows and matches labels, so load them here even if no group uses labels yet.
			Map membership = engine.membership.resolve(accountId, store.listGroups(accountId), servers, true)
			Map<Long, Map> groupByServer = membership.byServer as Map<Long, Map>
			Map via = membership.via as Map
			List<Map> rows = servers.collect { ComputeServer s ->
				Map g = groupByServer[s.id]
				ServerDirectory.summary(s) + [groupId: g?.id, groupName: g?.name, groupCreatedAt: g?.createdAt,
				                              groupVia: g ? via[g.id as String]?.get(s.id) : null,
				                              labels: (membership.labelsByServer as Map)[s.id] ?: []]
			}.sort { (it.name ?: '').toString().toLowerCase() }
			[success: true, servers: rows, labels: membership.knownLabels ?: []]
		}
	}

	// ====================================================================== actions

	def scan(ViewModel<Map> model) {
		guardWrite(model) { User user, Map params ->
			List<ComputeServer> targets = resolveServers(user, ids(params.serverIds))
			if(!targets) {
				return error(400, 'Select at least one server')
			}
			int queued = 0
			List<String> busy = []
			targets.each { ComputeServer s ->
				if(engine.queueScan(s, 'manual', user.username)) {
					queued++
				} else {
					busy << (s.displayName ?: s.name)
				}
			}
			[success: true, queued: queued, busy: busy, msg: "Checking ${queued} server(s) for updates".toString()]
		}
	}

	def apply(ViewModel<Map> model) {
		guardWrite(model) { User user, Map params ->
			List<ComputeServer> targets = resolveServers(user, ids(params.serverIds))
			if(!targets) {
				return error(400, 'Select at least one server')
			}
			List<String> packages = ScriptLibrary.toList(params.packages)
			if(packages && targets.size() > 1) {
				return error(400, 'Specific updates can only be selected for a single server')
			}
			Map opts = [
				securityOnly: truthy(params.securityOnly),
				reboot      : ScriptLibrary.rebootPolicy(params.reboot),
				excludes    : params.excludes,
				packages    : packages
			]
			Integer batch = params.batchSize ? Math.max(1, params.batchSize as Integer) : null
			Map run = engine.startRun(user.account.id, targets, opts,
				[kind: 'manual', trigger: 'manual', user: user.username, batchSize: batch, haltOnFailure: truthy(params.haltOnFailure)])
			[success: true, runId: run.id, msg: "Installing updates on ${targets.size()} server(s)".toString()]
		}
	}

	def saveGroup(ViewModel<Map> model) {
		guardWrite(model) { User user, Map params ->
			Long accountId = user.account.id
			Map input = params.group instanceof Map ? (Map)params.group : params
			String name = input.name?.toString()?.trim()
			if(!name) {
				return error(400, 'Name is required')
			}
			if(name.length() > 100) {
				return error(400, 'Name must be 100 characters or fewer')
			}
			List<Map> groups = store.listGroups(accountId)
			String id = input.id?.toString() ?: null
			if(groups.any { it.name?.toString()?.equalsIgnoreCase(name) && it.id != id }) {
				return error(400, "A group named '${name}' already exists")
			}
			Set<Long> allowed = engine.servers.list(accountId).collect { it.id } as Set
			List<Long> members = ids(input.serverIds).findAll { allowed.contains(it) }.unique()
			List<String> labels = GroupMembership.cleanLabels(input.labels)
			String labelMatch = input.labelMatch == 'all' ? 'all' : 'any'

			Map validation = [:]
			Map schedule = cleanSchedule((input.schedule ?: [:]) as Map, validation)
			Map policy = cleanPolicy((input.policy ?: [:]) as Map, validation)
			if(validation) {
				return error(400, validation.values().join(' '))
			}

			// A server belongs to one group only: move it out of any other group.
			List<String> moved = []
			groups.findAll { it.id != id }.each { Map other ->
				List<Long> otherIds = ((other.serverIds ?: []) as List).collect { it as Long }
				List<Long> overlap = otherIds.intersect(members)
				if(overlap) {
					store.updateGroup(accountId, other.id as String) { Map g -> g.serverIds = otherIds - overlap }
					moved << "${overlap.size()} from ${other.name}".toString()
				}
			}

			Map saved
			if(id) {
				saved = store.updateGroup(accountId, id) { Map g ->
					g.name = name
					g.description = input.description?.toString()?.take(500)
					g.serverIds = members
					g.labels = labels
					g.labelMatch = labelMatch
					// A changed schedule may legitimately need to fire again today.
					if(g.schedule != schedule) {
						g.lastRunKey = null
					}
					g.schedule = schedule
					g.policy = policy
				}
				if(saved == null) {
					return error(404, 'Group not found')
				}
			} else {
				saved = store.saveGroup(accountId, [name: name, description: input.description?.toString()?.take(500), serverIds: members,
				                                     labels: labels, labelMatch: labelMatch, schedule: schedule, policy: policy])
			}
			[success: true, group: saved, moved: moved]
		}
	}

	def deleteGroup(ViewModel<Map> model) {
		guardWrite(model) { User user, Map params ->
			boolean ok = store.deleteGroup(user.account.id, params.groupId as String)
			ok ? [success: true] : error(404, 'Group not found')
		}
	}

	def runGroup(ViewModel<Map> model) {
		guardWrite(model) { User user, Map params ->
			Map group = store.getGroup(user.account.id, params.groupId as String)
			if(group == null) {
				return error(404, 'Group not found')
			}
			if(!groupMembers(user.account.id, group)) {
				return error(400, 'The group has no servers')
			}
			group.accountId = user.account.id
			Map run = scheduler.startGroupRun(group, 'manual', user.username, null)
			[success: true, runId: run.id, msg: "Started update run for ${group.name}".toString()]
		}
	}

	def scanGroup(ViewModel<Map> model) {
		guardWrite(model) { User user, Map params ->
			Map group = store.getGroup(user.account.id, params.groupId as String)
			if(group == null) {
				return error(404, 'Group not found')
			}
			List<ComputeServer> targets = resolveServers(user, groupMembers(user.account.id, group))
			int queued = targets.count { engine.queueScan(it, 'manual', user.username) } as int
			[success: true, queued: queued, msg: "Checking ${queued} server(s) in ${group.name}".toString()]
		}
	}

	// ====================================================================== shaping

	private List<Long> groupMembers(Long accountId, Map group) {
		Map membership = engine.membership.resolve(accountId, store.listGroups(accountId), engine.servers.list(accountId))
		((membership.members as Map)[group.id as String] ?: []) as List<Long>
	}

	private Map groupRow(Map g, Map<Long, Map> rowById, Map membership) {
		String gid = g.id as String
		List<Long> memberIds = (((membership?.members as Map)?.get(gid)) ?: []) as List<Long>
		Map<Long, String> via = (((membership?.via as Map)?.get(gid)) ?: [:]) as Map<Long, String>
		Map<Long, String> conflicts = (((membership?.conflicts as Map)?.get(gid)) ?: [:]) as Map<Long, String>
		List<Map> members = memberIds.collect { rowById[it] }.findAll { it != null }
		// Manually added servers that are no longer managed / eligible.
		Set<Long> live = rowById.keySet()
		int missing = ((g.serverIds ?: []) as List).count { !live.contains(it as Long) } as int
		Map lastRun = g.lastRunId ? (engine.runs.get(g.lastRunId as String) ?: null) : null
		String lastRunStatus = lastRun?.status
		if(lastRunStatus == null && g.lastRunId) {
			try {
				lastRunStatus = store.getHistory(g.accountId as Long, g.lastRunId as String)?.status
			} catch(Throwable ignored) { }
		}
		Map schedule = (g.schedule ?: [:]) as Map
		[
			id            : g.id,
			name          : g.name,
			description   : g.description,
			serverIds     : ((g.serverIds ?: []) as List).collect { it as Long },
			labels        : GroupMembership.labelsOf(g),
			labelMatch    : g.labelMatch == 'all' ? 'all' : 'any',
			memberIds     : memberIds,
			memberCount   : members.size(),
			manualCount   : members.count { via[it.id as Long] == 'manual' },
			labelCount    : members.count { via[it.id as Long] == 'label' },
			missingCount  : missing,
			members       : members.collect { Map r ->
				[id: r.id, name: r.name, compliance: r.compliance, pendingCount: r.pendingCount, securityCount: r.securityCount,
				 rebootRequired: r.rebootRequired, via: via[r.id as Long], labels: r.labels ?: [], lastApply: r.lastApply?.outcome]
			}.sort { (it.name ?: '').toString().toLowerCase() },
			conflicts     : conflicts.collect { Long sid, String owner -> [id: sid, name: rowById[sid]?.name, group: owner] }
				.findAll { it.name }.sort { it.name.toString().toLowerCase() },
			compliantCount: members.count { it.compliance == 'compliant' },
			noncompliantCount: members.count { it.compliance == 'noncompliant' },
			securityCount : members.sum { (it.securityCount ?: 0) as int } ?: 0,
			failedCount   : members.count { it.lastApply?.outcome in ['failed', 'partial'] },
			schedule      : schedule,
			policy        : g.policy ?: [:],
			nextRun       : ScheduleCalculator.nextRun(schedule, Instant.now()),
			windowOpen    : ScheduleCalculator.activeWindow(schedule, Instant.now()) != null,
			lastRunAt     : g.lastRunAt,
			lastRunId     : g.lastRunId,
			lastRunStatus : lastRunStatus
		]
	}

	private static Map runSummary(Map run) {
		List results = (run.results ?: []) as List
		[
			id          : run.id,
			kind        : run.kind,
			title       : run.title,
			groupId     : run.groupId,
			groupName   : run.groupName,
			trigger     : run.trigger,
			user        : run.user,
			status      : run.status,
			startedAt   : run.startedAt,
			finishedAt  : run.finishedAt,
			serverCount : run.serverCount,
			doneCount   : results.size(),
			successCount: results.count { it.outcome == 'success' },
			failedCount : results.count { it.outcome in ['failed', 'partial'] },
			skippedCount: results.count { it.outcome == 'skipped' },
			haltReason  : run.haltReason,
			poweredOff  : run.poweredOff,
			options     : run.options
		]
	}

	// ====================================================================== validation

	private static Map cleanSchedule(Map input, Map errors) {
		Map out = [:]
		def interval = input.scanIntervalHours
		if(interval != null && interval.toString().trim() != '') {
			try {
				int h = (interval.toString() as BigDecimal).intValue()
				if(h < 0 || h > 2160) {
					errors.interval = 'Check interval must be between 0 and 2160 hours.'
				}
				out.scanIntervalHours = h
			} catch(Exception ignored) {
				errors.interval = 'Check interval must be a number.'
			}
		} else {
			out.scanIntervalHours = null
		}
		out.applyEnabled = truthy(input.applyEnabled)
		out.frequency = input.frequency == 'monthly' ? 'monthly' : 'weekly'
		List<String> days = ScriptLibrary.toList(input.daysOfWeek).collect { it.toUpperCase().take(3) }.findAll { ScheduleCalculator.DAYS.containsKey(it) }
		out.daysOfWeek = days
		out.weekOfMonth = (input.weekOfMonth?.toString() in ['1', '2', '3', '4', 'last']) ? input.weekOfMonth.toString() : '2'
		out.offsetDays = PluginSettings.intVal(input.offsetDays, 0, 0, 27)
		String time = (input.time ?: '02:00').toString().trim()
		try {
			LocalTime.parse(time)
			out.time = time
		} catch(Exception ignored) {
			errors.time = 'Start time must be HH:mm (24 hour).'
		}
		String tz = (input.timezone ?: 'UTC').toString()
		try {
			ZoneId.of(tz)
			out.timezone = tz
		} catch(Exception ignored) {
			errors.timezone = "Unknown time zone '${tz}'.".toString()
		}
		out.windowMinutes = PluginSettings.intVal(input.windowMinutes, 240, 15, 1440)
		if(out.applyEnabled && !days) {
			errors.days = 'Choose at least one day for the install schedule.'
		}
		return out
	}

	private static Map cleanPolicy(Map input, Map errors) {
		[
			securityOnly : truthy(input.securityOnly),
			reboot       : ScriptLibrary.rebootPolicy(input.reboot),
			excludes     : ScriptLibrary.toList(input.excludes).join(', '),
			batchSize    : input.batchSize ? PluginSettings.intVal(input.batchSize, 5, 1, 500) : null,
			haltOnFailure: truthy(input.haltOnFailure)
		]
	}

	// ====================================================================== plumbing

	private List<ComputeServer> resolveServers(User user, List<Long> serverIds) {
		if(!serverIds) {
			return []
		}
		engine.servers.list(user.account.id).findAll { serverIds.contains(it.id) }
	}

	private static List<Long> ids(Object value) {
		ScriptLibrary.toList(value).collect {
			try { it as Long } catch(Exception ignored) { null }
		}.findAll { it != null }
	}

	private static boolean truthy(Object v) {
		v != null && v.toString().toLowerCase() in ['true', 'on', '1', 'yes']
	}

	private static Map error(int status, String msg) {
		[success: false, msg: msg, _status: status]
	}

	private def guardRead(ViewModel<Map> model, Closure work) {
		guard(model, false, work)
	}

	private def guardWrite(ViewModel<Map> model, Closure work) {
		guard(model, true, work)
	}

	private def guard(ViewModel<Map> model, boolean write, Closure work) {
		User user = model?.user
		if(user == null || user.account == null) {
			return respond(error(401, 'Not signed in'))
		}
		if(write ? !UiSupport.canWrite(user) : !UiSupport.canRead(user)) {
			return respond(error(403, write ? 'You need Full access to Guest OS Updates for this action.' : 'You do not have access to Guest OS Updates.'))
		}
		Map params = params(model)
		if(write && model.request != null && model.request.method?.toUpperCase() != 'POST') {
			return respond(error(405, 'POST required'))
		}
		try {
			return respond(work.call(user, params) as Map)
		} catch(Throwable t) {
			log.error("Guest OS Updates API error: ${t.message}", t)
			return respond(error(500, t.message ?: t.class.simpleName))
		}
	}

	private static JsonResponse respond(Map body) {
		Integer status = body.remove('_status') as Integer
		JsonResponse r = JsonResponse.of(body)
		if(status) {
			r.status = status
		}
		return r
	}

	/** Merges route params, query string / form params and an optional JSON "payload" field. */
	private static Map params(ViewModel<Map> model) {
		Map p = [:]
		if(model?.object instanceof Map) {
			p.putAll((Map)model.object)
		}
		try {
			model?.request?.parameterMap?.each { String k, String[] v ->
				if(!p.containsKey(k)) {
					p[k] = v?.length == 1 ? v[0] : v?.toList()
				}
			}
		} catch(Throwable ignored) { }
		if(p.payload) {
			try {
				Object parsed = new JsonSlurper().parseText(p.payload.toString())
				if(parsed instanceof Map) {
					p.putAll((Map)parsed)
				}
			} catch(Exception ignored) { }
		}
		return p
	}

	private static List<String> commonTimezones() {
		['UTC', 'America/New_York', 'America/Chicago', 'America/Denver', 'America/Phoenix', 'America/Los_Angeles',
		 'America/Anchorage', 'Pacific/Honolulu', 'America/Toronto', 'America/Sao_Paulo', 'Europe/London', 'Europe/Dublin',
		 'Europe/Paris', 'Europe/Berlin', 'Europe/Amsterdam', 'Europe/Madrid', 'Europe/Rome', 'Europe/Stockholm',
		 'Europe/Warsaw', 'Europe/Athens', 'Africa/Johannesburg', 'Asia/Dubai', 'Asia/Kolkata', 'Asia/Singapore',
		 'Asia/Hong_Kong', 'Asia/Shanghai', 'Asia/Tokyo', 'Asia/Seoul', 'Australia/Perth', 'Australia/Sydney',
		 'Pacific/Auckland']
	}
}
