package com.guestosupdates.ui

import com.guestosupdates.engine.ComplianceView
import com.morpheusdata.core.AbstractReportProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.OptionType
import com.morpheusdata.model.ReportResult
import com.morpheusdata.model.ReportResultRow
import com.morpheusdata.response.ServiceResponse
import com.morpheusdata.views.HTMLResponse
import com.morpheusdata.views.ViewModel
import groovy.util.logging.Slf4j

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * "Guest OS Patch Compliance" under Operations > Reports: a point-in-time compliance report for
 * the tenant that runs the report, which can be scheduled and exported like other Morpheus reports.
 */
@Slf4j
class GuestOsUpdatesReportProvider extends AbstractReportProvider {

	static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)
	static final Map<String, String> STATE_LABELS = [compliant: 'Compliant', noncompliant: 'Updates pending', stale: 'Stale',
	                                                  error: 'Check failed', unknown: 'Not checked']
	static final Map<String, String> STATE_COLORS = [compliant: '#0aac23', noncompliant: '#fbb315', stale: '#8a94a3',
	                                                  error: '#dc3c3d', unknown: '#c2c2c2']

	final Plugin plugin
	final MorpheusContext morpheus
	private final UiSupport ui
	private final ComplianceView view

	GuestOsUpdatesReportProvider(Plugin plugin, MorpheusContext morpheus, UiSupport ui, ComplianceView view) {
		this.plugin = plugin
		this.morpheus = morpheus
		this.ui = ui
		this.view = view
	}

	@Override
	MorpheusContext getMorpheus() { morpheus }

	@Override
	Plugin getPlugin() { plugin }

	@Override
	String getCode() { 'guest-os-updates-compliance-report' }

	@Override
	String getName() { 'Guest OS Patch Compliance' }

	@Override
	String getDescription() {
		'Operating system update compliance for every managed Linux and Windows server: pending and security updates, restarts required, last install result, and breakdowns by OS, cloud and update group.'
	}

	@Override
	String getCategory() { 'inventory' }

	@Override
	Boolean getOwnerOnly() { false }

	@Override
	Boolean getMasterOnly() { false }

	@Override
	Boolean getSupportsAllZoneTypes() { true }

	@Override
	List<OptionType> getOptionTypes() {
		[
			new OptionType(code: 'gou-report-os', name: 'Operating System', fieldName: 'os', fieldContext: 'config', fieldLabel: 'Operating System Contains',
				displayOrder: 0, inputType: OptionType.InputType.TEXT, required: false, helpText: 'e.g. Windows, Ubuntu, Rocky. Leave blank for all.'),
			new OptionType(code: 'gou-report-group', name: 'Update Group', fieldName: 'group', fieldContext: 'config', fieldLabel: 'Update Group Contains',
				displayOrder: 1, inputType: OptionType.InputType.TEXT, required: false, helpText: 'Leave blank for all servers.'),
			new OptionType(code: 'gou-report-noncompliant', name: 'Only Non-Compliant', fieldName: 'onlyNoncompliant', fieldContext: 'config',
				fieldLabel: 'Only Servers That Need Attention', displayOrder: 2, inputType: OptionType.InputType.CHECKBOX, defaultValue: 'off', required: false),
			new OptionType(code: 'gou-report-updates', name: 'Include Security Updates', fieldName: 'includeUpdates', fieldContext: 'config',
				fieldLabel: 'List Pending Security Updates', displayOrder: 3, inputType: OptionType.InputType.CHECKBOX, defaultValue: 'off', required: false,
				helpText: 'Adds up to 25 pending security updates per server.')
		]
	}

	@Override
	ServiceResponse validateOptions(Map opts) {
		ServiceResponse.success()
	}

	@Override
	void process(ReportResult reportResult) {
		morpheus.report.updateReportResultStatus(reportResult, ReportResult.Status.generating).blockingAwait()
		try {
			Long accountId = reportResult.account?.id
			Map cfg = reportResult.configMap ?: [:]
			List<Map> rows = filter(view.build(accountId).rows as List<Map>, cfg)
			Map<Long, Map> statuses = truthy(cfg.includeUpdates) ? view.engine.store.listStatuses(accountId) : [:]

			List<ReportResultRow> out = []
			out << new ReportResultRow(section: ReportResultRow.SECTION_HEADER, displayOrder: 0L, dataMap: header(rows, cfg))
			long order = 0L
			rows.each { Map r ->
				Map data = [
					name          : r.name,
					ip            : r.ip ?: '',
					os            : r.osName ?: '',
					osType        : r.osType,
					cloud         : r.cloud ?: '',
					group         : r.groupName ?: '',
					compliance    : r.compliance,
					complianceText: STATE_LABELS[r.compliance as String] ?: r.compliance,
					pending       : r.lastScanAt ? (r.pendingCount ?: 0) : null,
					security      : r.lastScanAt ? (r.securityCount ?: 0) : null,
					rebootRequired: r.rebootRequired ? 'Yes' : 'No',
					lastCheck     : fmt(r.lastScanAt as Long),
					lastInstall   : r.lastApply?.outcome ?: '',
					lastInstallAt : fmt(r.lastApply?.finishedAt as Long),
					connection    : r.method ?: '',
					error         : (r.connectionError ?: r.scanError ?: (r.lastApply?.outcome in ['failed', 'partial'] ? r.lastApply?.error : null) ?: '').toString().take(300)
				]
				if(truthy(cfg.includeUpdates)) {
					List pkgs = ((statuses[r.id as Long]?.packages ?: []) as List).findAll { it.security }.take(25)
					data.securityUpdates = pkgs.collect { (it.kb ? "${it.kb} ${it.name}" : "${it.name} ${it.available ?: ''}").toString().trim() }.join('; ')
				}
				out << new ReportResultRow(section: ReportResultRow.SECTION_MAIN, displayOrder: ++order, dataMap: data)
			}
			out.collate(100).each { List<ReportResultRow> batch ->
				morpheus.report.appendResultRows(reportResult, batch).blockingGet()
			}
			morpheus.report.updateReportResultStatus(reportResult, ReportResult.Status.ready).blockingAwait()
		} catch(Throwable t) {
			log.error("Guest OS Updates compliance report failed: ${t.message}", t)
			morpheus.report.updateReportResultStatus(reportResult, ReportResult.Status.failed).blockingAwait()
		}
	}

	@Override
	HTMLResponse renderTemplate(ReportResult reportResult, Map<String, List<ReportResultRow>> reportRowsBySection) {
		Map header = (reportRowsBySection?.header?.find { it }?.dataMap ?: [:]) as Map
		List<Map> servers = (reportRowsBySection?.main ?: []).collect { it.dataMap as Map }
		ViewModel<Map> model = new ViewModel<>()
		model.object = reportModel(header, servers)
		return ui.getRenderer().renderTemplate('hbs/report', model)
	}

	// ------------------------------------------------------------------ pure helpers (unit tested)

	static List<Map> filter(List<Map> rows, Map cfg) {
		String os = cfg?.os?.toString()?.trim()?.toLowerCase()
		String group = cfg?.group?.toString()?.trim()?.toLowerCase()
		rows.findAll { Map r ->
			(!os || "${r.osName ?: ''} ${r.osFamily ?: ''} ${r.osType ?: ''}".toLowerCase().contains(os)) &&
				(!group || (r.groupName ?: '').toString().toLowerCase().contains(group)) &&
				(!truthy(cfg?.onlyNoncompliant) || r.compliance != 'compliant' || r.lastApply?.outcome in ['failed', 'partial'])
		}
	}

	static Map header(List<Map> rows, Map cfg) {
		List<String> filters = []
		if(cfg?.os) filters << "OS contains '${cfg.os}'".toString()
		if(cfg?.group) filters << "group contains '${cfg.group}'".toString()
		if(truthy(cfg?.onlyNoncompliant)) filters << 'only servers needing attention'
		[
			generatedAt    : fmt(System.currentTimeMillis()),
			filters        : filters ? filters.join(', ') : 'All managed Linux and Windows servers',
			stats          : ComplianceView.stats(rows),
			byOs           : ComplianceView.breakdown(rows) { it.osFamily as String },
			byCloud        : ComplianceView.breakdown(rows) { (it.cloud ?: 'No cloud') as String },
			byGroup        : ComplianceView.breakdown(rows) { (it.groupName ?: 'Not in a group') as String },
			securityBuckets: ComplianceView.securityBuckets(rows)
		]
	}

	/** Shapes stored rows for the template, including SVG geometry for the bars. */
	static Map reportModel(Map header, List<Map> servers) {
		Map stats = (header.stats ?: [:]) as Map
		int total = (stats.total ?: 0) as int
		[
			generatedAt  : header.generatedAt,
			filters      : header.filters,
			stats        : stats,
			hasSecurity  : servers.any { it.securityUpdates },
			overallBar   : segments(stats, total),
			legend       : ComplianceView.STATES.collect { [label: STATE_LABELS[it], color: STATE_COLORS[it], count: stats[it] ?: 0] },
			breakdowns   : [
				[title: 'By operating system', rows: breakdownRows(header.byOs as List)],
				[title: 'By update group', rows: breakdownRows(header.byGroup as List)],
				[title: 'By cloud', rows: breakdownRows(header.byCloud as List)]
			].findAll { it.rows },
			buckets      : bucketRows(header.securityBuckets as List),
			servers      : servers.collect { Map s -> s + [color: STATE_COLORS[s.compliance as String] ?: '#c2c2c2'] }
		]
	}

	static List<Map> segments(Map counts, int total) {
		if(total <= 0) {
			return []
		}
		double x = 0d
		ComplianceView.STATES.findAll { ((counts[it] ?: 0) as int) > 0 }.collect { String state ->
			int n = (counts[state] ?: 0) as int
			double w = 100d * n / total
			Map seg = [x: round(x), width: round(Math.max(0d, w - 0.4d)), color: STATE_COLORS[state], label: STATE_LABELS[state], count: n]
			x += w
			seg
		}
	}

	static List<Map> breakdownRows(List items) {
		(items ?: []).take(15).collect { Map b ->
			[key: b.key, total: b.total, compliancePercent: b.compliancePercent, securityServers: b.securityServers,
			 segments: segments(b, (b.total ?: 0) as int)]
		}
	}

	static List<Map> bucketRows(List items) {
		int max = Math.max(1, ((items ?: []).collect { (it.servers ?: 0) as int }.max() ?: 1) as int)
		(items ?: []).collect { Map b -> [label: b.label, servers: b.servers, width: round(100d * ((b.servers ?: 0) as int) / max)] }
	}

	static String fmt(Long epochMs) {
		epochMs ? FMT.format(Instant.ofEpochMilli(epochMs)) : ''
	}

	static boolean truthy(Object v) {
		v != null && v.toString().toLowerCase() in ['true', 'on', '1', 'yes']
	}

	private static double round(double d) {
		Math.round(d * 100d) / 100d
	}
}
