// AI Workspace dashboard — adaptive polling, tab UI, drag-to-reorder

(function () {
    // Something is STARTING and its state is about to change, so ask again soon.
    const POLL_FAST = 5000;
    // Nothing is moving. A minute is enough for a screen whose rows change only when a human
    // launches or stops something, and polling faster is what made the page unusable: every poll
    // rewrote the page, so a selection never survived long enough to be copied.
    const POLL_SLOW = 60000;

    // ---------------------------------------------------------------
    // localStorage: team definitions and session assignments
    // ---------------------------------------------------------------

    const TEAMS_KEY = 'sessionTeams';
    const ACTIVE_TAB_KEY = 'activeSessionTab';

    function loadTeams() {
        try {
            const raw = localStorage.getItem(TEAMS_KEY);
            if (raw) {
                const data = JSON.parse(raw);
                if (Array.isArray(data.teams) && typeof data.assignments === 'object') return data;
            }
        } catch (_) {}
        return { teams: ['Default'], assignments: {} };
    }

    function saveTeams(data) {
        localStorage.setItem(TEAMS_KEY, JSON.stringify(data));
    }

    // Key for localStorage assignments: "toolName:port"
    function teamKey(toolName, port) {
        return toolName + ':' + port;
    }

    function extractPort(card) {
        const portEl = card.querySelector('.session-port');
        return portEl ? parseInt(portEl.textContent.replace(':', ''), 10) : 0;
    }

    function extractToolName(card) {
        return card.querySelector('.session-name')?.textContent?.trim() || '';
    }

    // ---------------------------------------------------------------
    // Tab UI
    // ---------------------------------------------------------------

    function buildTabs() {
        const tabBar = document.getElementById('session-tab-bar');
        const panesContainer = document.getElementById('session-tab-panes');
        if (!tabBar || !panesContainer) return;

        const { teams, assignments } = loadTeams();
        const cards = Array.from(panesContainer.querySelectorAll('.session-card'));

        tabBar.innerHTML = '';
        panesContainer.querySelectorAll('.tab-pane').forEach(p => p.remove());

        if (teams.length <= 1) {
            tabBar.style.display = 'none';
            cards.forEach(c => { c.style.display = ''; });
            attachDragHandlers(panesContainer);
            return;
        }

        tabBar.style.display = '';

        const savedTab = localStorage.getItem(ACTIVE_TAB_KEY);
        const activeTeam = teams.includes(savedTab) ? savedTab : teams[0];

        // Create panes
        const panes = {};
        teams.forEach(team => {
            const pane = document.createElement('div');
            pane.className = 'tab-pane' + (team === activeTeam ? ' active' : '');
            pane.dataset.group = team;
            panesContainer.appendChild(pane);
            panes[team] = pane;
        });

        // Assign cards to panes; track saved position for sorting
        cards.forEach(card => {
            const tn  = extractToolName(card);
            const p   = extractPort(card);
            const key = teamKey(tn, p);
            const team = (assignments[key] && assignments[key].team) || 'Default';
            const pos  = (assignments[key] && assignments[key].position != null) ? assignments[key].position : Infinity;
            card._sortPos = pos;
            const pane = panes[team] || panes[teams[0]];
            if (pane) pane.appendChild(card);
        });

        // Sort cards within each pane by saved position
        teams.forEach(team => {
            const pane = panes[team];
            if (!pane) return;
            Array.from(pane.querySelectorAll('.session-card'))
                .sort((a, b) => (a._sortPos || 0) - (b._sortPos || 0))
                .forEach(c => pane.appendChild(c));
        });

        // Build tab buttons
        teams.forEach(team => {
            const btn = document.createElement('button');
            btn.className = 'tab-btn' + (team === activeTeam ? ' active' : '');
            btn.textContent = team;
            btn.onclick = () => switchTab(team);
            tabBar.appendChild(btn);
        });

        // "+" button to add a new team
        const addBtn = document.createElement('button');
        addBtn.className = 'tab-btn';
        addBtn.textContent = '+';
        addBtn.title = 'Add team';
        addBtn.onclick = addTeam;
        tabBar.appendChild(addBtn);

        teams.forEach(team => attachDragHandlers(panes[team]));

        // Prune stale assignments (sessions that no longer exist in DOM)
        const activeKeys = new Set(cards.map(c => teamKey(extractToolName(c), extractPort(c))));
        const pruned = {};
        Object.keys(assignments).forEach(k => { if (activeKeys.has(k)) pruned[k] = assignments[k]; });
        saveTeams({ teams, assignments: pruned });
    }

    function addTeam() {
        const name = prompt('Team name:');
        if (!name || !name.trim()) return;
        const trimmed = name.trim();
        const data = loadTeams();
        if (data.teams.includes(trimmed)) return;
        data.teams.push(trimmed);
        saveTeams(data);
        buildTabs();
        switchTab(trimmed);
    }

    function switchTab(team) {
        localStorage.setItem(ACTIVE_TAB_KEY, team);
        document.querySelectorAll('.tab-btn').forEach(btn => {
            btn.classList.toggle('active', btn.textContent === team);
        });
        document.querySelectorAll('#session-tab-panes .tab-pane').forEach(pane => {
            pane.classList.toggle('active', pane.dataset.group === team);
        });
    }

    // ---------------------------------------------------------------
    // Drag & drop reorder (within pane)
    // ---------------------------------------------------------------

    let _dragSrc = null;

    function attachDragHandlers(container) {
        if (!container) return;
        container.querySelectorAll('.session-card').forEach(card => {
            card.addEventListener('dragstart', onDragStart);
            card.addEventListener('dragend',   onDragEnd);
            card.addEventListener('dragover',  onDragOver);
            card.addEventListener('drop',      onDrop);
        });
    }

    function onDragStart(e) {
        _dragSrc = this;
        this.classList.add('dragging');
        e.dataTransfer.effectAllowed = 'move';
    }

    function onDragEnd() {
        this.classList.remove('dragging');
        document.querySelectorAll('.session-card').forEach(c => c.classList.remove('drag-over'));
        _dragSrc = null;
    }

    function onDragOver(e) {
        e.preventDefault();
        e.dataTransfer.dropEffect = 'move';
        document.querySelectorAll('.session-card').forEach(c => c.classList.remove('drag-over'));
        if (_dragSrc && this !== _dragSrc) this.classList.add('drag-over');
    }

    function onDrop(e) {
        e.preventDefault();
        if (!_dragSrc || _dragSrc === this) return;
        this.classList.remove('drag-over');

        const parent = this.parentNode;
        const cards  = Array.from(parent.querySelectorAll('.session-card'));
        const srcIdx = cards.indexOf(_dragSrc);
        const dstIdx = cards.indexOf(this);

        if (srcIdx < dstIdx) {
            parent.insertBefore(_dragSrc, this.nextSibling);
        } else {
            parent.insertBefore(_dragSrc, this);
        }

        // Persist new order
        const data = loadTeams();
        Array.from(parent.querySelectorAll('.session-card')).forEach((c, i) => {
            const tn  = extractToolName(c);
            const p   = extractPort(c);
            const key = teamKey(tn, p);
            if (!data.assignments[key]) data.assignments[key] = { team: 'Default' };
            data.assignments[key].position = i;
        });
        saveTeams(data);
    }

    // ---------------------------------------------------------------
    // ⋮ session menu (move to team)
    // ---------------------------------------------------------------

    window.openSessionMenu = function (e, toolName, port) {
        e.stopPropagation();
        const popup = document.getElementById('session-menu-popup');
        if (!popup) return;

        const { teams, assignments } = loadTeams();
        const key = teamKey(toolName, port);
        const currentTeam = (assignments[key] && assignments[key].team) || 'Default';

        popup.innerHTML = '';

        if (teams.length > 1) {
            const label = document.createElement('div');
            label.className = 'menu-item';
            label.style.cssText = 'font-size:11px;text-transform:uppercase;letter-spacing:.06em;pointer-events:none';
            label.textContent = 'Move to team';
            popup.appendChild(label);

            teams.filter(t => t !== currentTeam).forEach(team => {
                const item = document.createElement('div');
                item.className = 'menu-item';
                item.textContent = team;
                item.onclick = () => { moveSessionToTeam(toolName, port, team); popup.style.display = 'none'; };
                popup.appendChild(item);
            });
        }

        popup.style.display = 'block';
        const rect = e.target.getBoundingClientRect();
        popup.style.top  = (rect.bottom + window.scrollY + 4) + 'px';
        popup.style.left = Math.min(rect.left, window.innerWidth - 180) + 'px';
    };

    function moveSessionToTeam(toolName, port, team) {
        const data = loadTeams();
        const key = teamKey(toolName, port);
        if (!data.assignments[key]) data.assignments[key] = {};
        data.assignments[key].team = team;
        data.assignments[key].position = Infinity;
        saveTeams(data);
        buildTabs();
        switchTab(team);
    }

    document.addEventListener('click', () => {
        const p = document.getElementById('session-menu-popup');
        if (p) p.style.display = 'none';
    });

    function hasStarting(model) {
        const all = (model.managementServices || []).concat(model.activeSessions || []);
        return all.some(s => s.state === 'STARTING');
    }

    // Key for DOM element IDs: "toolName-port"
    function sessionKey(toolName, port) {
        return toolName + '-' + port;
    }

    function updateBadge(el, state) {
        el.className = 'badge badge-' + state;
        el.textContent = state;
    }

    /**
     * Reloads the page because its table no longer matches the server's.
     *
     * Refused when the page was itself reloaded a few seconds ago. A mismatch that a reload does
     * not cure would otherwise reload the page again the moment it loaded, over and over, several
     * times a second.
     */
    const SELF_RELOAD_MIN_GAP_MS = 10000;
    function reloadSelfUnlessLooping() {
        const KEY = 'aiw-self-reload-at';
        try {
            const last = Number(sessionStorage.getItem(KEY) || 0);
            if (Date.now() - last < SELF_RELOAD_MIN_GAP_MS) {
                console.warn('Not reloading again: this page reloaded itself less than '
                    + (SELF_RELOAD_MIN_GAP_MS / 1000) + ' s ago');
                return;
            }
            sessionStorage.setItem(KEY, String(Date.now()));
        } catch (e) {
            // storage unavailable: reload anyway, as before
        }
        location.reload();
    }

    async function pollStatus() {
        try {
            const r = await fetch('api/status');
            if (!r.ok) return;
            const model = await r.json();
            applyModel(model);
            applyCatalogStatus(model);
            applyPodRows(model);
            const interval = hasStarting(model) ? POLL_FAST : POLL_SLOW;
            setTimeout(pollStatus, interval);
        } catch (e) {
            setTimeout(pollStatus, POLL_SLOW);
        }
    }

    /**
     * Brings the Instances table up to date without rebuilding it.
     *
     * The previous version of this looked up a `.session-card` per session — the markup the
     * dashboard had before it became a table — found none, and called location.reload() on every
     * poll. The page reloaded every five seconds, which is why a selection could never survive
     * long enough to be copied.
     *
     * A cell is written only when its value actually differs, so a table that has not changed is
     * not touched at all.
     */
    function applyModel(model) {
        const rows = document.querySelectorAll('tr[data-port]');
        if (rows.length === 0) return;              // not the Instances screen

        const all = (model.managementServices || []).concat(model.activeSessions || []);
        const byPort = new Map(all.map(s => [String(s.port), s]));

        // A row appearing or disappearing changes the table's shape, and the server renders it.
        // That is the one case worth a reload, and it happens only when someone launched or
        // stopped something.
        // Compared with the instance count, not with byPort: two instances on one port (a failed
        // second launch) collapse into one map entry, and comparing with the map then reloaded
        // the page on every poll.
        let sameShape = rows.length === all.length;
        if (sameShape) {
            for (const row of rows) {
                if (!byPort.has(row.dataset.port)) { sameShape = false; break; }
            }
        }
        if (!sameShape) { reloadSelfUnlessLooping(); return; }

        for (const row of rows) {
            const svc = byPort.get(row.dataset.port);
            if (!svc) continue;
            const stateEl = row.querySelector('.cell-state');
            if (stateEl && stateEl.textContent.trim() !== svc.state) {
                stateEl.textContent = svc.state;
                stateEl.className = 'state-pill state-' + svc.state + ' cell-state';
            }
            applyOpenLink(row, svc);
        }
    }

    /**
     * Adds, updates or removes a row's Open link.
     *
     * An instance has no address until it is READY, so the server renders the link only for the
     * rows that had one at the time the page was drawn. Without this, an instance that becomes
     * READY while the page is open shows READY and no way to open it, and the person who just
     * started it has to reload the page to get the link.
     */
    function applyOpenLink(row, svc) {
        const actions = row.querySelector('.inst-actions');
        if (!actions) return;
        let open = actions.querySelector('a.btn-open');
        if (svc.accessUrl) {
            if (!open) {
                open = document.createElement('a');
                open.className = 'btn btn-open';
                open.target = '_blank';
                open.textContent = 'Open';
                actions.prepend(open);
            }
            if (open.getAttribute('href') !== svc.accessUrl) {
                open.setAttribute('href', svc.accessUrl);
            }
        } else if (open) {
            open.remove();
        }
    }

    /**
     * Brings the Pod's rows (one per tool, PupsIntegratedEnvironment_261224_oo01) up to date: the state, the Open
     * link, and which of Start and Stop is shown. A tool with no live instance in the model is STOPPED.
     */
    function applyPodRows(model) {
        const rows = document.querySelectorAll('tr[data-pod-tool]');
        if (rows.length === 0) return;              // not the Pod's page
        const all = (model.managementServices || []).concat(model.activeSessions || []);
        for (const row of rows) {
            const svc = all.find(s => s.toolName === row.dataset.podTool && s.state !== 'STOPPED');
            const state = svc ? svc.state : 'STOPPED';
            if (svc) row.dataset.podPort = String(svc.port);
            const pill = row.querySelector('.cell-state');
            if (pill && pill.textContent.trim() !== state) {
                pill.textContent = state;
                pill.className = 'state-pill state-' + state + ' cell-state';
            }
            applyOpenLink(row, svc || {});
            const start = row.querySelector('.pod-start');
            const stop = row.querySelector('.pod-stop');
            if (start) start.style.display = state === 'STOPPED' ? '' : 'none';
            if (stop) { stop.style.display = state === 'STOPPED' ? 'none' : ''; stop.disabled = false; stop.textContent = 'Stop'; }
        }
    }

    /** Reads the status once and applies it to the Pod's rows, without starting another polling chain. */
    async function refreshPodRows() {
        try {
            const r = await fetch('api/status');
            if (r.ok) applyPodRows(await r.json());
        } catch (e) {
            // the regular poll will try again
        }
    }

    /** Stops a tool on the Pod's page. The process gets a grace period to end, so the row is read again after it. */
    window.podStop = async function (name) {
        const row = document.querySelector('tr[data-pod-tool="' + name + '"]');
        if (!row) return;
        const btn = row.querySelector('.pod-stop');
        if (btn) { btn.disabled = true; btn.textContent = 'Stopping…'; }
        const r = await fetch('api/tool/' + encodeURIComponent(name) + '/' + row.dataset.podPort + '/stop', { method: 'POST' });
        if (!r.ok) {
            if (btn) { btn.disabled = false; btn.textContent = 'Stop'; }
            alert('Failed to stop ' + name);
            return;
        }
        setTimeout(refreshPodRows, 1000);
        setTimeout(refreshPodRows, 7000);
    };

    /** Opens or closes a tool's log under its row on the Pod's page; the log is read each time it is opened. */
    window.podLogs = async function (name) {
        const row = document.querySelector('tr[data-pod-tool="' + name + '"]');
        const logRow = document.getElementById('pod-log-row-' + name);
        const logEl = document.getElementById('pod-log-' + name);
        if (!row || !logRow || !logEl) return;
        const wasHidden = logRow.style.display === 'none';
        logRow.style.display = wasHidden ? 'table-row' : 'none';
        if (!wasHidden) return;
        logEl.textContent = 'Reading…';
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(name) + '/' + row.dataset.podPort + '/logs?lines=50');
            const data = await r.json();
            const lines = data.logs || [];
            logEl.textContent = lines.length > 0 ? lines.join('\n') : '(no log for ' + name + ' yet)';
        } catch (e) {
            logEl.textContent = 'Could not read the log: ' + e.message;
        }
    };

    /** Updates a Catalog tile's status line, only when it says something different. */
    function applyCatalogStatus(model) {
        (model.launchTools || []).forEach(tool => {
            const el = document.getElementById('tool-status-' + tool.name);
            if (el && el.textContent.trim() !== tool.status) el.textContent = tool.status;
        });
    }

    // ---------------------------------------------------------------
    // Management service actions
    // ---------------------------------------------------------------

    window.mgmtStart = async function (name, port) {
        await fetch('api/mgmt/' + name + '/start', { method: 'POST' });
        setTimeout(pollStatus, 300);
    };

    window.mgmtStop = async function (name, port) {
        await fetch('api/mgmt/' + name + '/stop?port=' + port, { method: 'POST' });
        setTimeout(pollStatus, 300);
    };

    // ---------------------------------------------------------------
    // Catalog: the launch form is hidden until asked for
    // ---------------------------------------------------------------

    window.toggleLaunchForm = function (name) {
        const form = document.getElementById('launch-form-' + name);
        if (!form) return;
        form.style.display = (form.style.display === 'none' || !form.style.display) ? 'block' : 'none';
    };

    // ---------------------------------------------------------------
    // Tool session actions
    // ---------------------------------------------------------------

    window.launchTool = async function (toolName) {
        const tile = document.getElementById('tool-tile-' + toolName);
        if (tile) {
            tile.style.opacity = '0.5';
            tile.style.pointerEvents = 'none';
        }

        const body = {};
        document.querySelectorAll('[id^="param-' + toolName + '-"]').forEach(el => {
            const key = el.id.replace('param-' + toolName + '-', '');
            const value = el.value.trim();
            if (value) body[key] = value;
        });

        const r = await fetch('api/tool/' + toolName + '/launch', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });

        if (r.ok) {
            // The one reload worth doing: the human just asked for a new instance, and the row
            // for it is rendered by the server.
            location.reload();
        } else {
            // The portal says why, for example which process holds the port that was asked for.
            const answer = await r.json().catch(() => ({}));
            alert(answer.error || 'Failed to launch ' + toolName);
            if (tile) {
                tile.style.opacity = '1';
                tile.style.pointerEvents = 'auto';
            }
        }
    };

    window.stopSession = async function (toolName, port, btn) {
        if (btn) { btn.disabled = true; btn.textContent = 'Stopping…'; }
        const r = await fetch('api/tool/' + toolName + '/' + port + '/stop', { method: 'POST' });
        if (r.ok) {
            const card = document.getElementById('session-' + sessionKey(toolName, port));
            if (card) {
                card.classList.add('stopping');
                card.addEventListener('transitionend', () => card.remove(), { once: true });
            }
        } else {
            if (btn) { btn.disabled = false; btn.textContent = 'Stop'; }
            alert('Failed to stop session');
        }
    };

    /**
     * Stops one instance from the Instances page or from an instance's own page.
     *
     * The Instances table renders one row per instance, keyed by data-tool and data-port, and
     * the row is removed once the server confirms the stop. An instance's own page has no such
     * row, so it reloads and lets the server say what is left. Paths are written from the root
     * because the templates already link that way (href="/instances/...").
     */
    window.stopTool = async function (toolName, port) {
        const row = document.querySelector(
            'tr[data-tool="' + toolName + '"][data-port="' + port + '"]');
        const btn = row ? row.querySelector('.btn-stop') : document.querySelector('.btn-stop');
        if (btn) { btn.disabled = true; btn.textContent = 'Stopping…'; }
        let ok = false;
        try {
            const r = await fetch('api/tool/' + toolName + '/' + port + '/stop', { method: 'POST' });
            ok = r.ok;
        } catch (e) {
            ok = false;
        }
        if (ok) {
            if (row) { row.remove(); } else { location.reload(); }
        } else {
            if (btn) { btn.disabled = false; btn.textContent = 'Stop'; }
            alert('Failed to stop ' + toolName + ' on port ' + port);
        }
    };

    // ---------------------------------------------------------------
    // Memo update (on blur)
    // ---------------------------------------------------------------

    document.addEventListener('DOMContentLoaded', () => {
        document.querySelectorAll('.memo-input').forEach(input => {
            input.addEventListener('blur', async e => {
                const toolName = e.target.dataset.toolName;
                const port = e.target.dataset.port;
                await fetch('api/tool/' + toolName + '/' + port + '/memo', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ memo: e.target.value })
                });
            });
        });

        buildTabs();

        // Ask once straight away: someone who has just launched something opens this page while
        // it is still STARTING, and waiting a minute to say so shows them a state that is
        // already wrong. pollStatus then picks its own interval — five seconds while anything
        // is starting, a minute once nothing is.
        pollStatus();
    });

    // ---------------------------------------------------------------
    // Directory browser modal
    // ---------------------------------------------------------------

    let _dirTargetInputId = null;

    window.openDirBrowser = async function (inputId) {
        _dirTargetInputId = inputId;
        const input = document.getElementById(inputId);
        const startPath = (input && input.value.trim()) || '~';
        await loadDirListing(startPath);
        document.getElementById('dir-modal-overlay').classList.add('open');
    };

    window.closeDirBrowser = function () {
        document.getElementById('dir-modal-overlay').classList.remove('open');
        _dirTargetInputId = null;
    };

    window.confirmDirBrowser = function () {
        const pathEl = document.getElementById('dir-modal-path');
        if (_dirTargetInputId && pathEl) {
            const input = document.getElementById(_dirTargetInputId);
            if (input) input.value = pathEl.textContent;
        }
        closeDirBrowser();
    };

    async function loadDirListing(path) {
        const r = await fetch('api/dirs?path=' + encodeURIComponent(path));
        if (!r.ok) return;
        const data = await r.json();

        document.getElementById('dir-modal-path').textContent = data.path;

        const list = document.getElementById('dir-modal-list');
        list.innerHTML = '';

        // Parent directory entry
        if (data.parent) {
            const up = document.createElement('div');
            up.className = 'dir-item dir-item-up';
            up.textContent = '⬆ ..';
            up.onclick = () => loadDirListing(data.parent);
            list.appendChild(up);
        }

        // Subdirectories
        data.dirs.forEach(name => {
            const item = document.createElement('div');
            item.className = 'dir-item';
            item.textContent = '📁 ' + name;
            item.onclick = () => loadDirListing(data.path + '/' + name);
            list.appendChild(item);
        });

        if (!data.parent && data.dirs.length === 0) {
            const empty = document.createElement('div');
            empty.className = 'dir-item';
            empty.style.color = 'var(--text-secondary)';
            empty.textContent = '(empty)';
            list.appendChild(empty);
        }
    }

    // Close modal when clicking outside
    document.addEventListener('DOMContentLoaded', () => {
        document.getElementById('dir-modal-overlay').addEventListener('click', e => {
            if (e.target === e.currentTarget) closeDirBrowser();
        });
    });

    // ── Download latest jar from GitHub Releases ──────────────────
    window.downloadTool = async function(name) {
        const btn = document.getElementById('btn-download-' + name);
        const status = document.getElementById('download-status-' + name);
        if (!btn) return;
        btn.disabled = true;
        btn.textContent = 'Downloading…';
        status.textContent = '';
        status.style.color = '';
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(name) + '/download', { method: 'POST' });
            const data = await r.json();
            if (data.success) {
                status.textContent = '✓ ' + (data.version || 'updated');
                status.style.color = 'var(--accent-green)';
                markReady(name);
            } else {
                status.textContent = '✗ ' + (data.error || 'failed');
                status.style.color = 'var(--accent-red)';
            }
        } catch (e) {
            status.textContent = '✗ ' + e.message;
            status.style.color = 'var(--accent-red)';
        } finally {
            btn.disabled = false;
            btn.textContent = 'Download Release';
        }
    };

    // The tool's jar is now present, so flip the tile status to launchable without waiting for a
    // reload (the server computes the same status live on the next render).
    function markReady(name) {
        const ts = document.getElementById('tool-status-' + name);
        if (ts) ts.textContent = 'Ready';
    }

    // Build the tool from GitHub source (clone → mvn install → copy uber-jar to ~/works).
    // The build runs on the server as a background job; we poll for its state.
    /**
     * Downloads the latest GitHub release of one tool and repoints ~/works/<jar> at it.
     *
     * The Catalog's "Download Latest Release" button has called this since the button was
     * added, but nothing defined it, so pressing it did nothing at all and the status line
     * next to it stayed empty.
     */
    /**
     * Asks the server to read every tool's repository, and writes the two versions it learns into
     * the tiles.
     *
     * <p>This is the only thing on the Catalog screen that reaches GitHub. The versions stay as
     * they are until this is pressed again; the Installed line is not touched here, since the
     * server reads it from the works directory on every draw.
     */
    /**
     * Opens or closes one instance's detail under its row.
     *
     * <p>The log is read the first time the row is opened, not when the page is drawn: reading
     * eleven log files to show none of them costs the same as showing them all
     * (SingleScreenAgain_260907_oo01).
     */
    window.toggleInstanceDetail = async function (toolName, port) {
        const key = toolName + '-' + port;
        const row = document.getElementById('detail-row-' + key);
        if (!row) return;

        const wasHidden = row.style.display === 'none';
        row.style.display = wasHidden ? 'table-row' : 'none';
        if (!wasHidden) return;

        const logEl = document.getElementById('detail-log-' + key);
        if (!logEl || logEl.dataset.loaded === 'yes') return;
        logEl.textContent = 'Reading…';
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(toolName) + '/' + port + '/logs?lines=50');
            const data = await r.json();
            const lines = data.logs || [];
            logEl.textContent = lines.length > 0
                ? lines.join('\n')
                : '(no log file for ' + toolName + ' on port ' + port + ')';
            logEl.dataset.loaded = 'yes';
        } catch (e) {
            logEl.textContent = 'Could not read the log: ' + e.message;
        }
    };

    // The Instances screen's own address now redirects here with ?detail=<tool>-<port>, so the
    // row it named opens by itself.
    document.addEventListener('DOMContentLoaded', function () {
        const asked = new URLSearchParams(location.search).get('detail');
        if (!asked) return;
        const row = document.getElementById('detail-row-' + asked);
        if (!row) return;
        const dash = asked.lastIndexOf('-');
        window.toggleInstanceDetail(asked.substring(0, dash), asked.substring(dash + 1));
        row.scrollIntoView({ block: 'center' });
    });

    /** Between one repository and the next, so that seven of them do not go out at once. */
    const BETWEEN_REPOSITORIES_MS = 3000;

    /**
     * Asks GitHub about each tool's repository in turn and writes each answer into its tile as it
     * arrives.
     *
     * One request per tool rather than one for all of them: reading all of them in one request
     * took thirty-five seconds during which nothing on the screen moved, and there was no way to
     * tell it apart from a request that had stopped answering. The button now counts, and each
     * tile fills in as its answer comes back.
     *
     * A tool whose repository could not be read keeps what it had and is named underneath. The
     * run carries on to the next tool either way.
     */
    window.refreshVersions = async function () {
        const btn = document.getElementById('btn-refresh-versions');
        const asOf = document.getElementById('versions-asof');
        const failedEl = document.getElementById('versions-failed');

        // Only the tiles that name a repository; the rest have nothing to ask about.
        const names = Array.from(document.querySelectorAll('.tool-tile[data-github]'))
            .map(function (tile) { return tile.id.replace('tool-tile-', ''); });
        if (names.length === 0) return;

        if (btn) btn.disabled = true;
        if (failedEl) failedEl.textContent = '';
        const failed = [];

        for (let i = 0; i < names.length; i++) {
            const name = names[i];
            if (btn) btn.textContent = 'Reading… ' + (i + 1) + ' / ' + names.length;

            const release = document.getElementById('version-release-' + name);
            const snapshot = document.getElementById('version-snapshot-' + name);
            const heldRelease = release ? release.textContent : '';
            const heldSnapshot = snapshot ? snapshot.textContent : '';
            if (release) release.textContent = 'reading…';
            if (snapshot) snapshot.textContent = 'reading…';

            try {
                const r = await fetch('api/versions/refresh/' + encodeURIComponent(name), { method: 'POST' });
                const data = await r.json();
                if (!r.ok || !data.success) throw new Error(data.error || 'request failed');
                // An empty answer is GitHub saying there is no release, not that it went
                // unasked. Those must not look the same on the screen.
                if (release) release.textContent = data.latestRelease || 'no release yet';
                if (snapshot) snapshot.textContent = data.latestSnapshot || 'no snapshot yet';
                if (asOf) asOf.textContent = 'as of ' + new Date().toLocaleString();
            } catch (e) {
                // Put back what the tile was showing: the tool still holds those versions.
                if (release) release.textContent = heldRelease;
                if (snapshot) snapshot.textContent = heldSnapshot;
                failed.push(name);
                if (failedEl) failedEl.textContent = 'could not read: ' + failed.join(', ');
            }

            if (i < names.length - 1) {
                await new Promise(function (done) { setTimeout(done, BETWEEN_REPOSITORIES_MS); });
            }
        }

        if (btn) { btn.disabled = false; btn.textContent = 'Refresh versions'; }
    };

    /**
     * Brings the Instances half up to date without redrawing the page.
     *
     * Each row's state, what the instance says it is doing, and its uptime are read again and
     * written into the cells that already exist, so an open Detail stays open and the Catalog
     * half is left alone. A page reload does the same job and loses both.
     *
     * When the set of running instances has itself changed — something started or stopped
     * elsewhere — there are rows to add or remove rather than cells to rewrite, and this reloads
     * the page instead of showing a table that is right in its cells and wrong in its rows.
     */
    window.refreshInstances = async function () {
        const btn = document.getElementById('btn-refresh-instances');
        const asOf = document.getElementById('instances-asof');
        const held = btn ? btn.textContent : '';
        if (btn) { btn.disabled = true; btn.textContent = 'Reading…'; }
        if (asOf) asOf.textContent = '';

        try {
            const r = await fetch('instances/rows');
            if (!r.ok) throw new Error('request failed');
            const rows = await r.json();

            const key = function (tool, port) { return tool + '\u0000' + port; };
            const onScreen = Array.from(document.querySelectorAll('tr[data-tool][data-port]'));
            const answered = new Set(rows.map(function (row) { return key(row.toolName, row.port); }));
            const changed = onScreen.length !== rows.length || onScreen.some(function (tr) {
                return !answered.has(key(tr.dataset.tool, Number(tr.dataset.port)));
            });
            if (changed) { reloadSelfUnlessLooping(); return; }

            const counts = { READY: 0, STARTING: 0, FAILED: 0, STOPPED: 0 };
            rows.forEach(function (row) {
                if (counts[row.state] !== undefined) counts[row.state] += 1;

                const tr = document.querySelector(
                    'tr[data-tool="' + row.toolName + '"][data-port="' + row.port + '"]');
                if (!tr) return;

                const pill = tr.querySelector('.cell-state');
                if (pill) {
                    pill.textContent = row.state;
                    pill.className = 'state-pill state-' + row.state + ' cell-state';
                }
                const activity = tr.querySelector('.inst-activity');
                if (activity) {
                    activity.textContent = row.activity ? row.activity : '—';
                    // An answer can be up to half an hour old, and the screen has to be able to
                    // say so rather than presenting it as current.
                    activity.title = row.activityAsOf ? 'as of ' + row.activityAsOf : '';
                }
                const detail = document.getElementById(
                    'detail-row-' + row.toolName + '-' + row.port);
                const uptime = detail ? detail.querySelector('.cell-uptime') : null;
                if (uptime) uptime.textContent = row.uptime ? row.uptime : '—';
            });

            const write = function (cls, value) {
                const el = document.querySelector(cls);
                if (el) el.textContent = value;
            };
            write('.count-running', counts.READY);
            write('.count-starting', counts.STARTING);
            write('.count-failed', counts.FAILED);
            write('.count-stopped', counts.STOPPED);

            if (asOf) asOf.textContent = 'as of ' + new Date().toLocaleString();
        } catch (e) {
            if (asOf) asOf.textContent = 'could not read the instances: ' + e.message;
        } finally {
            if (btn) { btn.disabled = false; btn.textContent = held || 'Refresh instances'; }
        }
    };

    // ---------------------------------------------------------------
    // Unattended refresh
    // ---------------------------------------------------------------

    // Long enough that a dashboard left open all day costs little: the versions pass asks GitHub
    // once per repository, and that quota is shared by every tab the operator has open.
    const AUTO_REFRESH_MS = 600000;

    /**
     * Presses both refresh buttons on a timer, so a dashboard left open does not go stale.
     *
     * Skips a turn while the tab is hidden. A background tab shows nobody anything, and the
     * versions pass would still spend GitHub requests. The next visible turn brings it up to date.
     */
    document.addEventListener('DOMContentLoaded', function () {
        if (!document.getElementById('btn-refresh-instances')
            && !document.getElementById('btn-refresh-versions')) {
            return; // not the dashboard screen
        }
        setInterval(function () {
            if (document.visibilityState === 'hidden') return;
            if (typeof window.refreshInstances === 'function') window.refreshInstances();
            if (typeof window.refreshVersions === 'function') window.refreshVersions();
        }, AUTO_REFRESH_MS);
    });

    // ── The Catalog's action list ─────────────────────────────────────────
    // Each tile has one list of actions and a Run button. Choosing an entry only enables Run: the
    // actions download, build and restart, and a stray choice in the list must not start one.

    /** Enables Run once an action is chosen. */
    window.actionChosen = function(name) {
        const sel = document.getElementById('action-' + name);
        const run = document.getElementById('btn-run-' + name);
        if (sel && run) run.disabled = !sel.value;
    };

    /** Starts the action chosen in the tile's list. */
    window.runAction = function(name) {
        const sel = document.getElementById('action-' + name);
        if (!sel || !sel.value) return;
        const action = {
            'download': window.downloadLatest,
            'build': window.buildSnapshot,
            'restart': window.restartAll,
            'build-restart': window.buildAndRestart
        }[sel.value];
        if (action) action(name);
    };

    /** While an action runs, the list and Run are disabled and Run says what is happening. */
    function busy(name, label) {
        const sel = document.getElementById('action-' + name);
        const run = document.getElementById('btn-run-' + name);
        if (sel) sel.disabled = true;
        if (run) { run.disabled = true; run.textContent = label; }
    }

    function idle(name) {
        const sel = document.getElementById('action-' + name);
        const run = document.getElementById('btn-run-' + name);
        if (sel) sel.disabled = false;
        if (run) { run.textContent = 'Run'; run.disabled = !(sel && sel.value); }
    }

    function showResult(status, ok, text) {
        status.textContent = (ok ? '\u2713 ' : '\u2717 ') + text;
        status.style.color = ok ? 'var(--accent-green)' : 'var(--accent-red)';
    }

    window.downloadLatest = async function(name) {
        const status = document.getElementById('download-status-' + name);
        if (!status) return;
        busy(name, 'Downloading\u2026');
        status.textContent = '';
        status.style.color = '';
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(name) + '/download', { method: 'POST' });
            const data = await r.json();
            if (r.ok && data.success) {
                showResult(status, true, (data.version || 'downloaded') + ' (' + (data.file || '') + ')');
            } else {
                showResult(status, false, data.error || 'download failed');
            }
        } catch (e) {
            showResult(status, false, e.message);
        } finally {
            idle(name);
        }
    };

    window.buildSnapshot = async function(name) {
        const status = document.getElementById('download-status-' + name);
        if (!status) return;
        busy(name, 'Building\u2026');
        status.textContent = '';
        status.style.color = '';
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(name) + '/build-snapshot', { method: 'POST' });
            const data = await r.json();
            if (!r.ok || !data.jobId) {
                showResult(status, false, data.error || 'failed to start build');
                return;
            }
            await pollBuild(name, data.jobId, null, status);
        } catch (e) {
            showResult(status, false, e.message);
        } finally {
            idle(name);
        }
    };

    // How many instances of a tool are running, read from the same status the dashboard shows.
    async function runningInstances(name) {
        const r = await fetch('api/status');
        const data = await r.json();
        const found = [];
        (function walk(node) {
            if (Array.isArray(node)) { node.forEach(walk); return; }
            if (node && typeof node === 'object') {
                if (node.toolName === name && typeof node.port === 'number') found.push(node.port);
                Object.values(node).forEach(walk);
            }
        })(data);
        return Array.from(new Set(found)).sort((a, b) => a - b);
    }

    /**
     * Follows a restart job until it ends, writing its progress and result into {@code status}.
     * Restart all and Build and restart both read their restart this way.
     */
    /**
     * Shows a job's log under the tile, following its end unless the person has scrolled up to read.
     * The status line keeps the same text as its tooltip.
     */
    function showJobLog(name, status, text) {
        status.title = text || '';
        const box = document.getElementById('job-log-' + name);
        if (!box) return;
        const atEnd = box.scrollTop + box.clientHeight >= box.scrollHeight - 4;
        box.hidden = false;
        box.textContent = text || '';
        if (atEnd) box.scrollTop = box.scrollHeight;
    }

    async function followRestart(name, jobId, ports, status, donePrefix) {
        const url = 'api/tool/' + encodeURIComponent(name) + '/build-status/' + encodeURIComponent(jobId);
        while (true) {
            await new Promise(res => setTimeout(res, 1500));
            let job;
            try { job = await (await fetch(url)).json(); } catch (e) { continue; }
            showJobLog(name, status, job.log);
            if (job.state === 'RUNNING') {
                status.textContent = '\u23f3 ' + (job.step || 'restarting');
                status.style.color = 'var(--text-secondary)';
            } else if (job.state === 'SUCCESS') {
                showResult(status, true, (donePrefix || '') + 'restarted ' + ports.length + ' instance(s)');
                return;
            } else {
                showResult(status, false, job.error || 'restart failed');
                return;
            }
        }
    }

    window.restartAll = async function(name) {
        const status = document.getElementById('download-status-' + name);
        if (!status) return;
        status.textContent = '';
        status.style.color = '';
        let ports;
        try {
            ports = await runningInstances(name);
        } catch (e) {
            showResult(status, false, e.message);
            return;
        }
        if (ports.length === 0) {
            status.textContent = 'No running instance of ' + name + '.';
            return;
        }
        if (!confirm('Restart ' + ports.length + ' instance(s) of ' + name + ' (port '
                + ports.join(', ') + '), one at a time?\n\nWork running inside them, such as imports '
                + 'and translations, is lost.')) {
            return;
        }
        busy(name, 'Restarting\u2026');
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(name) + '/restart-all', { method: 'POST' });
            const data = await r.json();
            if (!r.ok || !data.jobId) {
                showResult(status, false, data.error || 'failed to start the restart');
                return;
            }
            await followRestart(name, data.jobId, ports, status);
        } catch (e) {
            showResult(status, false, e.message);
        } finally {
            idle(name);
        }
    };

    /**
     * Build Snapshot, then Restart all once the build has succeeded; a failed build restarts
     * nothing. The server starts the restart (POST build-and-restart), so it happens even if this
     * page is closed during the build. Here the build is followed as Build Snapshot follows it, then
     * the restart the server started as Restart all follows it.
     */
    window.buildAndRestart = async function(name) {
        const status = document.getElementById('download-status-' + name);
        if (!status) return;
        status.textContent = '';
        status.style.color = '';
        let ports;
        try {
            ports = await runningInstances(name);
        } catch (e) {
            showResult(status, false, e.message);
            return;
        }
        const restartLine = ports.length === 0
                ? 'No instance of ' + name + ' is running now, so nothing will be restarted.'
                : 'Then, if the build succeeds, restart ' + ports.length + ' instance(s) (port '
                  + ports.join(', ') + ') one at a time. Work running inside them, such as imports '
                  + 'and translations, is lost.';
        if (!confirm('Build a snapshot of ' + name + '?\n\n' + restartLine)) return;
        busy(name, 'Building\u2026');
        try {
            const r = await fetch('api/tool/' + encodeURIComponent(name) + '/build-and-restart', { method: 'POST' });
            const data = await r.json();
            if (!r.ok || !data.jobId) {
                showResult(status, false, data.error || 'failed to start build');
                return;
            }
            const built = await pollBuild(name, data.jobId, null, status);
            if (!built || built.state !== 'SUCCESS') return;   // pollBuild has shown the failure
            // The server starts the restart when the build ends; wait for it to say which job.
            const url = 'api/tool/' + encodeURIComponent(name) + '/build-status/' + encodeURIComponent(data.jobId);
            let next = built;
            for (let i = 0; i < 40 && !next.nextJobId && !next.nextSkipped; i++) {
                await new Promise(res => setTimeout(res, 500));
                try { next = await (await fetch(url)).json(); } catch (e) { /* transient; ask again */ }
            }
            if (!next.nextJobId) {
                showResult(status, false, 'built ' + (built.file || 'snapshot') + ', but '
                        + (next.nextSkipped || 'the restart did not start'));
                return;
            }
            busy(name, 'Restarting\u2026');
            await followRestart(name, next.nextJobId, ports, status, 'built ' + (built.file || 'snapshot') + ', ');
        } catch (e) {
            showResult(status, false, e.message);
        } finally {
            idle(name);
        }
    };

    // ── The GPU broker tile: watched, not started ─────────────────────────
    // Reads the broker's queues through the portal (api/gpu-broker/queues) every few seconds while
    // the page is visible, and draws one row per queue. The tile starts nothing.
    const BROKER_POLL_MS = 5000;

    function brokerCell(tr, text, cls) {
        const td = document.createElement('td');
        td.textContent = text;
        if (cls) td.className = cls;
        tr.appendChild(td);
        return td;
    }

    async function refreshBroker() {
        const status = document.getElementById('gpu-broker-status');
        const table = document.getElementById('gpu-broker-queues');
        if (!status || !table) return;
        const tbody = table.querySelector('tbody');
        let data;
        try {
            data = await (await fetch('api/gpu-broker/queues')).json();
        } catch (e) {
            status.textContent = 'could not ask the portal: ' + e.message;
            status.className = 'tool-tile-status broker-unreachable';
            return;
        }
        if (!data.reachable) {
            status.textContent = 'cannot reach the broker at ' + data.url + ': ' + (data.error || 'no answer');
            status.className = 'tool-tile-status broker-unreachable';
            tbody.textContent = '';
            return;
        }
        const queues = data.queues || [];
        const pending = queues.reduce((n, q) => n + q.pendingJobs, 0);
        const active = queues.reduce((n, q) => n + q.activeSlots, 0);
        status.textContent = 'reachable: ' + queues.length + ' queue(s), ' + active + ' job(s) running, '
                + pending + ' waiting · ' + new Date().toLocaleTimeString();
        status.className = 'tool-tile-status';
        tbody.textContent = '';
        for (const q of queues) {
            const tr = document.createElement('tr');
            brokerCell(tr, q.name);
            const eps = brokerCell(tr, '');
            for (const ep of q.endpoints) {
                const line = document.createElement('div');
                line.textContent = ep.address + ' ' + ep.health;
                line.className = ep.health === 'UP' ? 'ep-up' : 'ep-down';
                eps.appendChild(line);
            }
            if (q.endpoints.length === 0) eps.textContent = 'none';
            brokerCell(tr, q.activeSlots + ' / ' + q.totalSlots);
            brokerCell(tr, String(q.pendingJobs));
            tbody.appendChild(tr);
        }
    }

    document.addEventListener('DOMContentLoaded', function () {
        if (!document.getElementById('gpu-broker-queues')) return;
        refreshBroker();
        setInterval(function () {
            if (document.visibilityState !== 'hidden') refreshBroker();
        }, BROKER_POLL_MS);
    });

    async function pollBuild(name, jobId, btn, status) {
        const url = 'api/tool/' + encodeURIComponent(name) + '/build-status/' + encodeURIComponent(jobId);
        while (true) {
            await new Promise(res => setTimeout(res, 2000));
            let data;
            try {
                const r = await fetch(url);
                data = await r.json();
            } catch (e) {
                continue; // transient; keep polling
            }
            if (data.state === 'RUNNING') {
                status.textContent = '⏳ ' + (data.step || 'building…');
                status.style.color = 'var(--text-secondary)';
                showJobLog(name, status, data.log);
            } else if (data.state === 'SUCCESS') {
                status.textContent = '✓ built ' + (data.file || 'snapshot');
                status.style.color = 'var(--accent-green)';
                showJobLog(name, status, data.log);
                markReady(name);
                return data;
            } else {
                status.textContent = '✗ ' + (data.error || 'build failed');
                status.style.color = 'var(--accent-red)';
                showJobLog(name, status, data.log);
                return data;
            }
        }
    }

})();
