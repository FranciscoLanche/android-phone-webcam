<script lang="ts">
  import * as api from "./api";
  import { t } from "./i18n";

  let { snap }: { snap: api.Snapshot } = $props();

  const caps = $derived(snap.companionCaps);
  const st = $derived(snap.companionStatus);
  const active = $derived(caps?.cameras.find((c) => c.id === caps.active) ?? null);
  const lenses = $derived(caps?.cameras.filter((c) => c.facing === "back") ?? []);
  const streaming = $derived(snap.cameraOn && snap.status?.kind === "streaming");

  let manual = $state(false);
  let iso = $state(400);
  let exposureMs = $state(16.7);
  let focus = $state(-1);
  let wb = $state("auto");
  let zoom = $state(1);
  let commandError = $state("");

  function run(action: Promise<void>) {
    commandError = "";
    void action.catch((error: unknown) => {
      commandError = error instanceof Error ? error.message : String(error);
    });
  }

  // Sync local sliders with what the phone reports as applied.
  $effect(() => {
    if (!st) return;
    manual = st.manual;
    iso = st.iso;
    exposureMs = Math.round((st.exposureNs / 1e6) * 10) / 10;
    focus = st.focusDiopters;
    wb = st.wb;
    zoom = st.zoom;
  });

  const isoMin = $derived(active?.isoMin ?? 100);
  const isoMax = $derived(active?.isoMax ?? 3200);
  const expMinMs = $derived(Math.round(((active?.exposureMinNs ?? 64_518) / 1e6) * 1000) / 1000);
  const expMaxMs = $derived(Math.round(((active?.exposureMaxNs ?? 32_000_000_000) / 1e6) * 10) / 10);
  const expControlMaxMs = $derived(Math.min(expMaxMs, 1000 / (st?.fps || snap.settings.fps || 30)));
  const maxFocus = $derived(active?.maxFocusDiopters ?? 0);
  const maxZoom = $derived(active?.maxZoom ?? 10);

  const isoChoices = $derived(
    [100, 200, 400, 800, 1600, 3200, 6400].filter((v) => v >= isoMin && v <= isoMax),
  );
  const exposureChoices = $derived(
    [0.1, 0.5, 1, 2, 4, 8, 16, 30, 66, 100, 250, 500].filter((v) => v >= expMinMs && v <= expControlMaxMs),
  );

  function sendManual(extra: Record<string, unknown> = {}) {
    run(api.companionCommand({ cmd: "manual", enabled: manual, iso, exposureNs: Math.round(Math.min(exposureMs, expControlMaxMs) * 1e6), wb, ...extra }));
  }

  function pickLens(lens: api.CompanionLens) {
    run(api.updateSettings({ cameraId: lens.cameraId, companionPhysicalId: lens.physicalId }));
  }

  function setFocus(d: number) {
    focus = d;
    sendManual({ focusDiopters: d });
  }

  function setZoom(r: number) {
    zoom = r;
    run(api.companionCommand({ cmd: "zoom", ratio: r }));
  }

  function toggleTorch(on: boolean) {
    run(api.companionCommand({ cmd: "torch", on }));
  }

  function reset() {
    manual = false;
    run(api.companionCommand({ cmd: "reset" }));
  }
</script>

<section class="section">
  <h2>{t("pro.title")}</h2>
  {#if !streaming}
    <p class="hint">{t("pro.needsCamera")}</p>
  {/if}
  <div class="card pro" class:off={!streaming}>
    {#if commandError}
      <p class="hint" role="alert">{commandError}</p>
    {/if}
    {#if caps}
      <div class="row">
        <span class="row-text">
          <span>{t("pro.lens")}</span>
          <span class="row-hint">
            {caps.device} · Android {caps.android}
            {#if active}· {active.focal.toFixed(1)} mm · f/{active.aperture.toFixed(1)}{#if active.ois} · OIS{/if}{/if}
          </span>
        </span>
      </div>
      <div class="lenses">
        {#each lenses as lens (lens.id)}
          <button
            class="lens"
            class:picked={lens.id === caps.active}
            disabled={!streaming}
            onclick={() => pickLens(lens)}>
            <strong>{t("pro.lens")} {lens.id}</strong>
            <span>{lens.sensorWidth}×{lens.sensorHeight} · ISO {lens.isoMin}–{lens.isoMax}</span>
            <span>{lens.focal.toFixed(1)} mm · f/{lens.aperture.toFixed(1)}</span>
            <span>{(lens.exposureMinNs / 1e6).toFixed(2)}–{(lens.exposureMaxNs / 1e6).toFixed(0)} ms · {(lens.maxFocusDiopters).toFixed(1)} dpt · {lens.maxZoom.toFixed(1)}×</span>
            {#if lens.ois}<span>OIS</span>{/if}
            {#if lens.raw}<span>RAW</span>{/if}
          </button>
        {/each}
      </div>

      {#if active}
        <div class="row">
          <span class="row-text">
            <span>{t("pro.manual")}</span>
            <span class="row-hint">{t("pro.manual.hint")}</span>
          </span>
          <input type="checkbox" checked={manual} disabled={!streaming || !active.manual} onchange={(e) => { manual = e.currentTarget.checked; sendManual(); }} />
        </div>

        <label class="slider">
          <span>ISO · {iso}</span>
          <input type="range" min={isoMin} max={isoMax} step="1" value={iso} disabled={!streaming || !manual}
            oninput={(e) => { iso = Number(e.currentTarget.value); }} onchange={() => sendManual()} />
          {#if isoChoices.length > 0}
            <div class="chips">
              {#each isoChoices as v (v)}
                <button class="chip" class:picked={iso === v} disabled={!streaming || !manual} onclick={() => { iso = v; sendManual(); }}>{v}</button>
              {/each}
            </div>
          {/if}
        </label>

        <label class="slider">
          <span>{t("pro.exposure")} · {exposureMs} ms</span>
          <input type="range" min={Math.max(expMinMs, 0.05)} max={Math.max(expMinMs, expControlMaxMs)} step="0.1" value={exposureMs} disabled={!streaming || !manual}
            oninput={(e) => { exposureMs = Number(e.currentTarget.value); }} onchange={() => sendManual()} />
          {#if exposureChoices.length > 0}
            <div class="chips">
              {#each exposureChoices as v (v)}
                <button class="chip" class:picked={Math.abs(exposureMs - v) < 0.05} disabled={!streaming || !manual} onclick={() => { exposureMs = v; sendManual(); }}>{v} ms</button>
              {/each}
            </div>
          {/if}
        </label>

        {#if maxFocus > 0}
          <label class="slider">
            <span>{t("pro.focus")} · {focus < 0 ? t("pro.focus.auto") : `${focus.toFixed(2)} dpt`}</span>
            <input type="range" min="0" max={Math.min(maxFocus, 10)} step="0.01" value={focus < 0 ? 0 : focus} disabled={!streaming}
              oninput={(e) => { focus = Number(e.currentTarget.value); }} onchange={() => setFocus(focus)} />
            <div class="chips">
              <button class="chip" class:picked={focus < 0} disabled={!streaming} onclick={() => setFocus(-1)}>{t("pro.focus.auto")}</button>
              <button class="chip" disabled={!streaming} onclick={() => setFocus(0)}>{t("pro.focus.infinity")}</button>
            </div>
          </label>
        {/if}

        <label class="slider">
          <span>{t("pro.wb")} · {wb}</span>
          <select value={wb} disabled={!streaming || !manual} onchange={(e) => { wb = e.currentTarget.value; sendManual({ wbGains: null }); }}>
            <option value="auto">{t("pro.wb.auto")}</option>
            <option value="daylight">{t("pro.wb.daylight")}</option>
            <option value="cloudy">{t("pro.wb.cloudy")}</option>
            <option value="tungsten">{t("pro.wb.tungsten")}</option>
            <option value="fluorescent">{t("pro.wb.fluorescent")}</option>
          </select>
        </label>

        <label class="slider">
          <span>{t("pro.zoom")} · {zoom.toFixed(1)}×</span>
          <input type="range" min="1" max={Math.min(maxZoom, 10)} step="0.1" value={zoom} disabled={!streaming}
            oninput={(e) => { zoom = Number(e.currentTarget.value); }} onchange={() => setZoom(zoom)} />
        </label>

        {#if active.hasFlash}
          <div class="row">
            <span class="row-text"><span>{t("ctl.torch")}</span></span>
            <input type="checkbox" checked={st?.torch ?? false} disabled={!streaming} onchange={(e) => toggleTorch(e.currentTarget.checked)} />
          </div>
        {/if}

        <button class="chip" disabled={!streaming} onclick={reset}>{t("pro.reset")}</button>
      {/if}
    {:else}
      <p class="hint">{t("pro.waiting")}</p>
    {/if}
  </div>
</section>

<style>
  .pro { display: flex; flex-direction: column; gap: 12px; }
  .pro.off { opacity: 0.55; }
  .lenses { display: grid; grid-template-columns: repeat(auto-fill, minmax(120px, 1fr)); gap: 8px; }
  .lens { display: flex; flex-direction: column; align-items: flex-start; gap: 2px; padding: 8px 10px; border-radius: 8px; border: 1px solid var(--border, #333); background: transparent; color: inherit; cursor: pointer; font-size: 12px; text-align: left; }
  .lens.picked { border-color: var(--accent, #4f9cf9); outline: 1px solid var(--accent, #4f9cf9); }
  .slider { display: flex; flex-direction: column; gap: 6px; font-size: 13px; }
  .slider input[type="range"] { width: 100%; }
  .slider select { padding: 6px 8px; border-radius: 6px; background: transparent; color: inherit; border: 1px solid var(--border, #333); }
  .chips { display: flex; flex-wrap: wrap; gap: 6px; }
  .chip { padding: 4px 8px; border-radius: 999px; border: 1px solid var(--border, #333); background: transparent; color: inherit; cursor: pointer; font-size: 12px; }
  .chip.picked { border-color: var(--accent, #4f9cf9); background: var(--accent, #4f9cf9); color: #fff; }
  .chip:disabled { opacity: 0.45; cursor: default; }
</style>
