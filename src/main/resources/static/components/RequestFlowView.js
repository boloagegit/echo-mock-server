/**
 * RequestFlowView - "Processing flow" of request records: Receive request → Compare rules → Simulate response or forward (the road not taken is downplayed) → Return to the calling end,
 * and allocation of processing time. The data is organized by {@link RequestFlow.build}; when the container is wide enough, it is arranged horizontally, otherwise it is arranged from top to bottom.
 */
const RequestFlowView = {
  props: {
    item: { type: Object, required: true },
    ruleDescription: { type: String, default: '' }
  },
  emits: ['show-trace'],
  inject: ['t'],
  computed: {
    flow() {
      return RequestFlow.build(this.item.log, this.item._detail || null, this.item.matchChainData || null);
    },
    segments() { return RequestFlow.timingSegments(this.flow.timing); },
    description() { return this.flow.match.description || this.ruleDescription; },
    skippedShown() { return this.flow.match.skipped.slice(0, 3); },
    replyStatusTone() {
      const status = this.flow.reply.status;
      if (status == null) { return ''; }
      return status >= 500 ? 'is-bad' : status >= 400 ? 'is-warn' : 'is-ok';
    },
    conduitTone() {
      if (this.flow.reply.tone === 'bad') return 'is-bad';
      if (this.flow.route === 'notFound' || this.flow.reply.tone === 'warn') return 'is-warn';
      return 'is-ok';
    },
    vuCells() {
      const totalCells = 24;
      const segs = this.segments;
      if (!segs.length) return [];
      const cells = [];
      let used = 0;
      segs.forEach((seg, idx) => {
        let count = idx === segs.length - 1
          ? totalCells - used
          : Math.max(1, Math.round((seg.width / 100) * totalCells));
        count = Math.min(count, totalCells - used);
        const cls = 'is-' + seg.key + (seg.tone === 'bad' ? ' is-bad' : '');
        for (let i = 0; i < count; i++) cells.push({ id: idx + '-' + i, cls });
        used += count;
      });
      while (cells.length < totalCells) cells.push({ id: 'idle-' + cells.length, cls: 'is-idle' });
      return cells;
    }
  },
  methods: {
    ms(value) { return Number(value || 0).toLocaleString(); },
    shortId(id) { return id ? String(id).slice(0, 8) : ''; },
    targetName(value) {
      if (!value) { return ''; }
      const separator = value.indexOf('|');
      return separator === -1 ? value.trim() : value.slice(0, separator).trim();
    },
    targetUrl(value) {
      if (!value) { return ''; }
      const separator = value.indexOf('|');
      return separator === -1 ? '' : value.slice(separator + 1).trim();
    },
    stepIcon(tone) {
      return { ok: 'bi-check-circle-fill', warn: 'bi-exclamation-circle-fill', bad: 'bi-x-circle-fill' }[tone] || 'bi-dash-circle';
    },
    segmentLabel(segment) {
      return this.t('stats.flow.time_' + segment.key, { ms: this.ms(segment.ms) });
    }
  },
  template: `
    <div class="rf rf-rack" :class="[conduitTone, {'is-forward': flow.route==='forward', 'is-not-found': flow.route==='notFound'}]">
      <div class="rf-rack-head" aria-hidden="true">
        <div class="rf-rack-head-group">
          <span class="rf-screw"></span>
          <span class="rf-rack-label">SIGNAL RACK // {{flow.received.protocol}}</span>
        </div>
        <div class="rf-rack-head-group">
          <span class="rf-rack-metric">{{ms(flow.timing.totalMs)}} ms</span>
          <span class="rf-screw"></span>
        </div>
      </div>

      <ol class="rf-steps" :aria-label="t('stats.flow.title')">
        <!-- 1. Request received -->
        <li class="rf-step rf-received">
          <section class="rf-card is-ok">
            <div class="rf-card-head">
              <h4 class="rf-title"><span class="rf-led is-ok" aria-hidden="true"></span><span class="rf-step-no" aria-hidden="true">01</span>{{flow.received.jms ? t('stats.flow.receivedJms') : t('stats.flow.received')}}</h4>
              <span v-if="flow.received.clientIp" class="rf-chip-meta">{{flow.received.clientIp}}</span>
            </div>
            <div class="rf-lcd">
              <code class="rf-strong">{{flow.received.jms ? flow.received.endpoint : (flow.received.method + ' ' + flow.received.endpoint)}}</code>
              <div class="rf-muted">{{flow.received.protocol}}<template v-if="!flow.received.jms && flow.received.targetHost && flow.received.targetHost!=='default'"> · Host: {{flow.received.targetHost}}</template></div>
            </div>
          </section>
        </li>

        <!-- 2. Comparison rules -->
        <li class="rf-step rf-match">
          <section class="rf-card" :class="'is-' + flow.match.tone">
            <div class="rf-card-head">
              <h4 class="rf-title"><span class="rf-led" :class="'is-' + flow.match.tone" aria-hidden="true"></span><span class="rf-step-no" aria-hidden="true">02</span>{{t('stats.flow.match')}}</h4>
              <span v-if="flow.match.matchTimeMs!=null" class="rf-chip-meta">{{ms(flow.match.matchTimeMs)}} ms</span>
            </div>
            <div class="rf-lcd">
              <div>
                <template v-if="flow.match.candidateCount===0">{{t('stats.flow.noCandidates')}}</template>
                <template v-else>
                  <span v-if="flow.match.candidateCount!=null">{{t('stats.flow.candidates', {count: flow.match.candidateCount})}} · </span>
                  <template v-if="flow.match.matched"><b>{{t('stats.flow.matched')}}</b> <code :title="flow.match.ruleId">{{shortId(flow.match.ruleId)}}</code></template>
                  <b v-else>{{t('stats.flow.noneMatched')}}</b>
                </template>
              </div>
              <div v-if="flow.match.matched && (description || flow.match.byFallback)" class="rf-muted">
                <template v-if="description">{{description}}</template><template v-if="description && flow.match.byFallback"> · </template><template v-if="flow.match.byFallback">{{t('stats.flow.byFallback')}}</template>
              </div>
              <div v-if="flow.match.nearMiss" class="rf-muted">{{t('stats.flow.nearMiss', {rule: shortId(flow.match.nearMiss.ruleId), score: flow.match.nearMiss.score})}}</div>
              <div v-if="flow.match.skipped.length" class="rf-skipped">
                <div class="rf-skipped-head"><i class="bi bi-skip-forward" aria-hidden="true"></i>{{t('stats.flow.skipped', {count: flow.match.skipped.length})}}</div>
                <div v-for="skip in skippedShown" :key="skip.ruleId" class="rf-muted rf-skipped-row">
                  <code :title="skip.ruleId">{{shortId(skip.ruleId)}}</code>
                  <span v-if="skip.required">{{t('stats.flow.skippedState', {required: skip.required, current: skip.current})}}</span>
                  <span v-else>{{skip.detail}}</span>
                </div>
                <div v-if="flow.match.skipped.length > skippedShown.length" class="rf-muted">{{t('stats.flow.skippedMore', {count: flow.match.skipped.length - skippedShown.length})}}</div>
              </div>
              <button v-if="flow.match.hasTrace" type="button" class="rf-link" @click="$emit('show-trace')">
                {{t('stats.flow.showTrace')}}<i class="bi bi-chevron-right" aria-hidden="true"></i>
              </button>
            </div>
          </section>
        </li>

        <!-- 3. Simulated response/forwarding (or rule not found) -->
        <li class="rf-step rf-route">
          <div v-if="flow.route==='notFound'" class="rf-fork is-single">
            <section class="rf-card is-warn">
              <div class="rf-card-head">
                <h4 class="rf-title"><span class="rf-led is-warn" aria-hidden="true"></span><span class="rf-step-no" aria-hidden="true">03</span>{{t('stats.flow.notFound')}}</h4>
                <span class="rf-state-tag is-warn">MISS</span>
              </div>
              <div class="rf-lcd">{{t('stats.flow.notFoundDetail')}}</div>
            </section>
          </div>
          <div v-else class="rf-fork">
            <section class="rf-card" :class="'is-' + flow.mock.tone" :aria-current="flow.route==='mock' ? 'step' : null">
              <div class="rf-card-head">
                <h4 class="rf-title">
                  <span class="rf-led" :class="'is-' + flow.mock.tone" aria-hidden="true"></span>{{flow.mock.sse && flow.route==='mock' ? t('stats.flow.sse') : t('stats.flow.mock')}}
                </h4>
                <span class="rf-state-tag" :class="'is-' + flow.mock.tone">{{flow.route==='mock' ? 'ACTIVE' : 'OFF'}}</span>
              </div>
              <div class="rf-lcd">
                <template v-if="flow.route==='mock'">
                  <div v-if="flow.mock.fault"><span class="rf-pill is-warn"><i class="bi bi-lightning" aria-hidden="true"></i>{{t('rules.fault_' + flow.mock.fault)}}</span></div>
                  <div v-else-if="flow.mock.sse">{{t('stats.flow.sseEvents', {count: flow.mock.sseEventCount})}}</div>
                  <div v-else>{{t('stats.flow.mockContent')}}</div>
                  <div v-if="flow.mock.delayMs" class="rf-muted">{{t('stats.flow.delay', {ms: ms(flow.mock.delayMs)})}}</div>
                  <div v-if="flow.mock.scenario" class="rf-muted">{{t('stats.flow.scenario', {name: flow.mock.scenario.name})}}{{flow.mock.scenario.from}} → <b>{{flow.mock.scenario.to}}</b></div>
                </template>
                <div v-else class="rf-muted">{{t('stats.flow.notTaken')}}</div>
              </div>
            </section>
            <section class="rf-card" :class="'is-' + flow.forward.tone" :aria-current="flow.route==='forward' ? 'step' : null">
              <div class="rf-card-head">
                <h4 class="rf-title"><span class="rf-led" :class="'is-' + flow.forward.tone" aria-hidden="true"></span>{{t('stats.flow.forward')}}</h4>
                <span class="rf-state-tag" :class="'is-' + flow.forward.tone">{{flow.route==='forward' ? (flow.forward.outcome==='failed' ? 'FAULT' : 'ACTIVE') : 'OFF'}}</span>
              </div>
              <div class="rf-lcd">
                <template v-if="flow.route==='forward'">
                  <div class="rf-muted">{{flow.forward.byRule ? t('stats.flow.forwardByRule') : t('stats.flow.forwardUnmatched')}}</div>
                  <div v-if="flow.forward.target">
                    <span>{{targetName(flow.forward.target)}}</span>
                    <code v-if="targetUrl(flow.forward.target)" class="rf-url">{{targetUrl(flow.forward.target)}}</code>
                  </div>
                  <div v-if="flow.forward.outcome==='failed'"><span class="rf-pill is-bad">{{t('stats.flow.forwardFailed')}}</span> <span class="rf-error">{{flow.forward.proxyError}}</span></div>
                  <div v-else-if="flow.forward.proxyStatus!=null">{{t('stats.flow.forwardStatus')}} <span class="rf-pill" :class="flow.forward.outcome==='errorStatus' ? 'is-warn' : 'is-ok'">{{flow.forward.proxyStatus}}</span></div>
                  <div v-else>{{t('stats.flow.forwardDone')}}</div>
                  <div v-if="flow.forward.delayMs" class="rf-muted">{{t('stats.flow.delay', {ms: ms(flow.forward.delayMs)})}}</div>
                </template>
                <div v-else class="rf-muted">{{t('stats.flow.notTaken')}}</div>
              </div>
            </section>
          </div>
        </li>

        <!-- 4. Return to the calling party -->
        <li class="rf-step rf-reply">
          <section class="rf-card" :class="'is-' + flow.reply.tone">
            <div class="rf-card-head">
              <h4 class="rf-title"><span class="rf-led" :class="'is-' + flow.reply.tone" aria-hidden="true"></span><span class="rf-step-no" aria-hidden="true">04</span>{{flow.reply.jms ? t('stats.flow.replyJms') : t('stats.flow.reply')}}</h4>
              <span v-if="!flow.reply.connectionReset && flow.reply.status!=null" class="rf-pill" :class="replyStatusTone">HTTP {{flow.reply.status}}</span>
            </div>
            <div class="rf-lcd">
              <div v-if="flow.reply.connectionReset">{{t('stats.flow.connectionReset')}}</div>
              <div v-else-if="flow.reply.status!=null"><span class="rf-strong">{{t('stats.flow.total', {ms: ms(flow.timing.totalMs)})}}</span><span v-if="flow.reply.emptyResponse" class="rf-muted"> · {{t('stats.flow.emptyResponse')}}</span></div>
              <div v-else-if="flow.reply.jms">{{t('stats.flow.replySent')}} · {{t('stats.flow.total', {ms: ms(flow.timing.totalMs)})}}</div>
              <div v-else class="rf-muted">{{t('stats.flow.total', {ms: ms(flow.timing.totalMs)})}}</div>
            </div>
          </section>
        </li>
      </ol>

      <section class="rf-time" :aria-label="t('stats.flow.timeTitle', {ms: ms(flow.timing.totalMs)})">
        <div class="rf-time-head">
          <span class="rf-time-title">{{t('stats.flow.timeTitle', {ms: ms(flow.timing.totalMs)})}}</span>
        </div>
        <div v-if="vuCells.length" class="rf-vu" aria-hidden="true">
          <span v-for="cell in vuCells" :key="cell.id" class="rf-vu-cell" :class="cell.cls"></span>
        </div>
        <ul class="rf-legend">
          <li v-for="segment in segments" :key="segment.key"><i class="rf-swatch" :class="'is-' + segment.key + (segment.tone==='bad' ? ' is-bad' : '')" aria-hidden="true"></i>{{segmentLabel(segment)}}</li>
        </ul>
        <div v-if="flow.timing.delayMs" class="rf-note">{{t('stats.flow.delayNote')}}</div>
        <div v-if="flow.timing.sse" class="rf-note">{{t('stats.flow.sseNote')}}</div>
        <div v-if="!flow.complete" class="rf-note">{{t('stats.flow.loadingDetail')}}</div>
      </section>
    </div>
  `
};
