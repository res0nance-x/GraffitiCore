import {onSectionShow, showSection} from './app.js';
import {graffiti, type UpdateCheckResponse} from './graffiti-api.js';

// ── Help Documentation Navigation & Dynamic Loading ─────────────────────────
const showHelpBtn = document.getElementById('btn-show-help') as HTMLButtonElement | null;
const closeHelpBtn = document.getElementById('btn-close-help') as HTMLButtonElement | null;
const helpContentEl = document.getElementById('help-content') as HTMLElement | null;

export function parseHelpHtmlSections(htmlText: string): string {
   const parser = new DOMParser();
   const doc = parser.parseFromString(htmlText, 'text/html');
   const body = doc.body;
   if (!body || !body.children.length) {
      return '';
   }

   // Ensure all links open safely in a new window/tab
   doc.querySelectorAll('a[href]').forEach(a => {
      a.setAttribute('target', '_blank');
      a.setAttribute('rel', 'noopener');
   });

   // Ensure images have the msg-img class for consistent styling
   doc.querySelectorAll('img').forEach(img => {
      img.classList.add('msg-img');
   });

   const cards: string[] = [];
   let currentCardNodes: string[] = [];

   for (let i = 0; i < body.children.length; i++) {
      const child = body.children[i];
      const isHeader = /^H[1-3]$/i.test(child.tagName);

      if (isHeader && currentCardNodes.length > 0) {
         cards.push(`<section class="net-card">\n${currentCardNodes.join('\n')}\n</section>`);
         currentCardNodes = [];
      }
      currentCardNodes.push(child.outerHTML);
   }

   if (currentCardNodes.length > 0) {
      cards.push(`<section class="net-card">\n${currentCardNodes.join('\n')}\n</section>`);
   }

   return cards.join('\n\n');
}

export async function loadHelpDocumentation(): Promise<void> {
   if (!helpContentEl) return;
   try {
      const resp = await fetch('help.html?t=' + Date.now());
      if (!resp.ok) {
         throw new Error(`HTTP ${resp.status}`);
      }
      const text = await resp.text();
      helpContentEl.innerHTML = parseHelpHtmlSections(text);
   } catch (err) {
      console.error('Failed to load help.html:', err);
      helpContentEl.innerHTML = `<section class="net-card"><p style="color:var(--danger, #f44336); font-size:0.9rem;">Failed to load help documentation.</p></section>`;
   }
}

if (showHelpBtn) {
   showHelpBtn.addEventListener('click', () => {
      loadHelpDocumentation();
      showSection('section-help');
   });
}

if (closeHelpBtn) {
   closeHelpBtn.addEventListener('click', () => {
      showSection('section-settings');
   });
}

onSectionShow('section-help', () => {
   loadHelpDocumentation();
});

// ── Appearance Settings ───────────────────────────────────────────────────────
const themeSel = document.getElementById('settings-theme') as HTMLSelectElement | null;
const fontSizeSel = document.getElementById('settings-font-size') as HTMLSelectElement | null;
const fontFamilySel = document.getElementById('settings-font-family') as HTMLSelectElement | null;
const messagesEl = document.getElementById('messages') as HTMLElement | null;

function applyTheme(theme: string): void {
   if (!theme) theme = 'dark-sage';
   if (theme === 'dark') theme = 'dark-sage';
   if (theme === 'light') theme = 'light-purple';

   document.documentElement.setAttribute('data-theme', theme);
   if (themeSel) themeSel.value = theme;

   const metaTheme = document.querySelector('meta[name="theme-color"]');
   if (metaTheme) {
      metaTheme.setAttribute('content', theme.startsWith('light') ? '#ffffff' : '#000000');
   }
}

function applyMessageAppearance(size: string, family: string): void {
   document.documentElement.style.setProperty('--app-font-size', size);
   if (messagesEl) {
      messagesEl.style.setProperty('--message-font-family', family);
   }
   if (fontSizeSel) fontSizeSel.value = size;
   if (fontFamilySel) fontFamilySel.value = family;
}

async function loadAppearanceSettings(): Promise<void> {
   try {
      const storedTheme = await graffiti.getStore('graffiti:theme');
      applyTheme(storedTheme || 'dark-sage');
   } catch {
      applyTheme('dark-sage');
   }

   const size = await graffiti.getStore('graffiti:message-font-size') || '100%';
   const family = await graffiti.getStore('graffiti:message-font-family') || 'inherit';
   applyMessageAppearance(size, family);
}

if (themeSel) {
   themeSel.addEventListener('change', async () => {
      const selectedTheme = themeSel.value;
      applyTheme(selectedTheme);
      await graffiti.setStore('graffiti:theme', selectedTheme);
   });
}

if (fontSizeSel) {
   fontSizeSel.addEventListener('change', async () => {
      await graffiti.setStore('graffiti:message-font-size', fontSizeSel.value);
      const family = fontFamilySel?.value || 'inherit';
      applyMessageAppearance(fontSizeSel.value, family);
   });
}

if (fontFamilySel) {
   fontFamilySel.addEventListener('change', async () => {
      await graffiti.setStore('graffiti:message-font-family', fontFamilySel.value);
      const size = fontSizeSel?.value || '100%';
      applyMessageAppearance(size, fontFamilySel.value);
   });
}

// Apply settings initially
void loadAppearanceSettings();



// ── Storage Management ────────────────────────────────────────────────────────
function formatSize(bytes: number | null | undefined): string {
   if (bytes == null) return '';
   if (bytes < 1024) return `${bytes} B`;
   if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
   return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function escHtml(str: string): string {
   return String(str)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;')
      .replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

async function loadStorageInfo(): Promise<void> {
   try {
      const res = await graffiti.getStorage();
      const overallEl = document.getElementById('storage-total-overall');
      if (overallEl) overallEl.textContent = formatSize(res.overall);

      const quotaInput = document.getElementById('settings-storage-quota') as HTMLInputElement | null;
      if (quotaInput) {
         try {
            const quotaRes = await graffiti.getQuota();
            quotaInput.value = quotaRes.quota > 0 ? String(Math.round(quotaRes.quota / (1024 * 1024))) : '';
         } catch (e) {
            console.error('Failed to load quota:', e);
         }
      }

      const listEl = document.getElementById('storage-list');
      if (!listEl) return;
      listEl.replaceChildren();

      if (res.storage.length === 0) {
         const empty = document.createElement('div');
         empty.className = 'empty-row';
         empty.textContent = 'No storage statistics available.';
         listEl.appendChild(empty);
         return;
      }

      for (const item of res.storage) {
         const card = document.createElement('div');
         card.className = 'net-item-card';
         card.innerHTML = `
            <div class="net-item-header">
               <div class="net-item-user">
                  <img class="msg-avatar" src="${graffiti.avatarUrl(item.key)}" width="32" height="32" alt="">
                  <span class="net-item-name">${escHtml(item.name)}</span>
               </div>
            </div>
            <div class="net-item-details">
               <div class="net-detail-row">
                  <span class="detail-label">Storage Used:</span>
                  <span>${formatSize(item.size)}</span>
               </div>
            </div>
            <div class="net-item-actions">
               <button class="btn-export-storage" type="button" title="Export all messages for ${escHtml(item.name)} as a portable file">Export</button>
               <button class="btn-purge-half" type="button">Purge 1/2</button>
               <button class="btn-purge-all" style="color: red; border-color: red;" type="button">Purge All</button>
            </div>
         `;

         card.querySelector<HTMLButtonElement>('.btn-export-storage')?.addEventListener('click', async () => {
            try {
               await graffiti.exportMessages({ identity: item.key });
            } catch (e) {
               alert(`Export failed: ${(e as Error).message}`);
            }
         });

         card.querySelector<HTMLButtonElement>('.btn-purge-half')!.addEventListener('click', async () => {
            if (!confirm(`Purge oldest half of messages for "${item.name}"?`)) return;
            try {
               await graffiti.purgeStorage(item.key, 'half');
               await loadStorageInfo();
            } catch (e) {
               alert(`Purge failed: ${(e as Error).message}`);
            }
         });

         card.querySelector<HTMLButtonElement>('.btn-purge-all')!.addEventListener('click', async () => {
            if (!confirm(`Purge ALL messages for "${item.name}"? This cannot be undone.`)) return;
            try {
               await graffiti.purgeStorage(item.key, 'all');
               await loadStorageInfo();
            } catch (e) {
               alert(`Purge failed: ${(e as Error).message}`);
            }
         });

         listEl.appendChild(card);
      }
   } catch (e) {
      console.error('Failed to load storage info:', e);
   }
}

// ── About / Version & Update Notifications ────────────────────────────────────
const UPDATE_CHECK_SETTING_KEY = 'graffiti:update-check-enabled';
const appVersionEl = document.getElementById('settings-app-version') as HTMLElement | null;
const updateBannerEl = document.getElementById('update-banner') as HTMLElement | null;
const updateBannerTitleEl = document.getElementById('update-banner-title') as HTMLElement | null;
const updateBannerNotesEl = document.getElementById('update-banner-notes') as HTMLElement | null;
const btnBannerDownload = document.getElementById('btn-update-banner-download') as HTMLButtonElement | null;
const btnBannerReleases = document.getElementById('btn-update-banner-releases') as HTMLButtonElement | null;
const btnBannerDismiss = document.getElementById('btn-update-banner-dismiss') as HTMLButtonElement | null;
const navSettingsIndicator = document.getElementById('nav-settings-indicator') as HTMLElement | null;
const updateCheckToggle = document.getElementById('settings-update-check-enabled') as HTMLInputElement | null;
const updateStatusEl = document.getElementById('settings-update-status') as HTMLElement | null;
const btnCheckUpdates = document.getElementById('btn-settings-check-updates') as HTMLButtonElement | null;
const btnSettingsDownload = document.getElementById('btn-settings-update-download') as HTMLButtonElement | null;
const btnSettingsReleases = document.getElementById('btn-settings-update-releases') as HTMLButtonElement | null;

let latestUpdateInfo: UpdateCheckResponse | null = null;

function formatBuildDateTag(buildDate: string): string {
   const trimmed = buildDate.trim();
   if (!trimmed || trimmed === 'Unknown') return '';
   return 'v' + trimmed.replace(/-/g, '.').replace(/:/g, '.');
}

function openUpdateUrl(url?: string): void {
   if (!url) return;
   graffiti.openExternalUrl(url).catch((e) => {
      alert(`Failed to open link: ${(e as Error).message}`);
   });
}

function renderUpdateUi(info: UpdateCheckResponse | null, manualCheck = false): void {
   latestUpdateInfo = info;

   const hasUpdate = Boolean(info && info.updateAvailable && info.latestBuildDate);
   const showBanner = Boolean(hasUpdate && info && !info.dismissed && (info.enabled || manualCheck));
   const showDot = Boolean(hasUpdate && info && info.enabled);

   if (navSettingsIndicator) {
      navSettingsIndicator.classList.toggle('is-active', showDot);
   }

   if (updateBannerEl) {
      if (showBanner && info) {
         const tag = info.latestTag || formatBuildDateTag(info.latestBuildDate || '') || info.latestBuildDate || '';
         if (updateBannerTitleEl) {
            updateBannerTitleEl.textContent = tag ? `Update available: ${tag}` : 'Update available';
         }
         if (updateBannerNotesEl) {
            if (info.notes) {
               updateBannerNotesEl.textContent = info.notes;
               updateBannerNotesEl.hidden = false;
            } else {
               updateBannerNotesEl.textContent = '';
               updateBannerNotesEl.hidden = true;
            }
         }
         if (btnBannerDownload) {
            btnBannerDownload.hidden = !(info.downloadUrl || info.url);
         }
         if (btnBannerReleases) {
            btnBannerReleases.hidden = !(info.url && info.downloadUrl && info.url !== info.downloadUrl);
         }
         updateBannerEl.hidden = false;
      } else {
         updateBannerEl.hidden = true;
      }
   }

   if (btnSettingsDownload) {
      btnSettingsDownload.hidden = !(hasUpdate && (info?.downloadUrl || info?.url));
   }
   if (btnSettingsReleases) {
      btnSettingsReleases.hidden = !(hasUpdate && info?.url && info?.downloadUrl && info.url !== info.downloadUrl);
   }

   if (updateStatusEl) {
      if (!info) {
         updateStatusEl.textContent = '';
      } else if (hasUpdate) {
         const tag = info.latestTag || formatBuildDateTag(info.latestBuildDate || '') || info.latestBuildDate || '';
         updateStatusEl.textContent = tag ? `Update available: ${tag}` : 'Update available';
      } else if (info.error) {
         updateStatusEl.textContent = manualCheck ? `Could not check: ${info.error}` : '';
      } else if (!info.enabled && !manualCheck) {
         updateStatusEl.textContent = 'Automatic checks disabled';
      } else if (info.checked) {
         updateStatusEl.textContent = 'Up to date';
      } else {
         updateStatusEl.textContent = '';
      }
   }
}

async function loadAppVersion(): Promise<void> {
   if (!appVersionEl) return;
   try {
      const ver = await graffiti.getVersion();
      const tag = formatBuildDateTag(ver);
      appVersionEl.textContent = tag ? `${ver} (${tag})` : ver;
   } catch {
      appVersionEl.textContent = 'Unknown';
   }
}

async function loadUpdateCheckSetting(): Promise<boolean> {
   try {
      const stored = await graffiti.getStore(UPDATE_CHECK_SETTING_KEY);
      const enabled = stored !== 'false';
      if (updateCheckToggle) updateCheckToggle.checked = enabled;
      return enabled;
   } catch {
      return true;
   }
}

async function runUpdateCheck(force = false): Promise<void> {
   if (force && btnCheckUpdates) {
      btnCheckUpdates.disabled = true;
   }
   if (force && updateStatusEl) {
      updateStatusEl.textContent = 'Checking…';
   }
   try {
      const res = await graffiti.checkForUpdates(force);
      if (updateCheckToggle) updateCheckToggle.checked = res.enabled;
      renderUpdateUi(res, force);
   } catch (e) {
      if (force && updateStatusEl) {
         updateStatusEl.textContent = `Could not check: ${(e as Error).message}`;
      }
   } finally {
      if (force && btnCheckUpdates) {
         btnCheckUpdates.disabled = false;
      }
   }
}

btnBannerDownload?.addEventListener('click', () => {
   openUpdateUrl(latestUpdateInfo?.downloadUrl || latestUpdateInfo?.url);
});

btnBannerReleases?.addEventListener('click', () => {
   openUpdateUrl(latestUpdateInfo?.url);
});

btnSettingsDownload?.addEventListener('click', () => {
   openUpdateUrl(latestUpdateInfo?.downloadUrl || latestUpdateInfo?.url);
});

btnSettingsReleases?.addEventListener('click', () => {
   openUpdateUrl(latestUpdateInfo?.url);
});

btnBannerDismiss?.addEventListener('click', async () => {
   const buildDate = latestUpdateInfo?.latestBuildDate;
   if (updateBannerEl) updateBannerEl.hidden = true;
   if (!buildDate) return;
   try {
      await graffiti.dismissUpdate(buildDate);
      if (latestUpdateInfo) latestUpdateInfo.dismissed = true;
   } catch (e) {
      console.warn('Failed to persist dismissed update:', e);
   }
});

btnCheckUpdates?.addEventListener('click', () => {
   void runUpdateCheck(true);
});

updateCheckToggle?.addEventListener('change', async () => {
   const enabled = updateCheckToggle.checked;
   try {
      await graffiti.setStore(UPDATE_CHECK_SETTING_KEY, enabled ? 'true' : 'false');
      if (!enabled) {
         if (updateBannerEl) updateBannerEl.hidden = true;
         if (navSettingsIndicator) navSettingsIndicator.classList.remove('is-active');
         if (updateStatusEl) updateStatusEl.textContent = 'Automatic checks disabled';
      } else {
         await runUpdateCheck(false);
      }
   } catch (e) {
      updateCheckToggle.checked = !enabled;
      alert(`Failed to save setting: ${(e as Error).message}`);
   }
});

void loadAppVersion();
void loadUpdateCheckSetting().then((enabled) => {
   if (enabled) {
      window.setTimeout(() => void runUpdateCheck(false), 2500);
   }
});

// Reload storage info and version when entering Settings tab
onSectionShow('section-settings', async () => {
   updateBatterySettingsUi();
   await Promise.all([loadStorageInfo(), loadAppVersion(), loadUpdateCheckSetting(), loadAndroidPackViewerSettings()]);
});

async function loadAndroidPackViewerSettings(): Promise<void> {
   const card = document.getElementById('settings-card-android-pack-viewer');
   const toggle = document.getElementById('settings-pack-allow-external-links') as HTMLInputElement | null;
   if (!card || !toggle || !(window as any).Android) return;
   card.hidden = false;
   try {
      const stored = await graffiti.getStore('graffiti:pack-allow-external-links');
      toggle.checked = stored === 'true';
   } catch (e) {
      console.warn('Failed to load pack external links setting:', e);
   }
}

const packAllowExternalLinksToggle = document.getElementById('settings-pack-allow-external-links') as HTMLInputElement | null;
if (packAllowExternalLinksToggle) {
   packAllowExternalLinksToggle.addEventListener('change', async () => {
      const enabled = packAllowExternalLinksToggle.checked;
      try {
         await graffiti.setStore('graffiti:pack-allow-external-links', enabled ? 'true' : 'false');
      } catch (e) {
         packAllowExternalLinksToggle.checked = !enabled;
         alert(`Failed to save setting: ${(e as Error).message}`);
      }
   });
}

void loadAndroidPackViewerSettings();

function updateBatterySettingsUi(): void {
   const card = document.getElementById('settings-card-android-battery');
   if (!card || !(window as any).Android?.openBatterySettings) return;
   card.hidden = false;
   const isOptimized = (window as any).Android?.isBatteryOptimized?.() ?? true;
   const statusEl = document.getElementById('settings-battery-status');
   const btn = document.getElementById('btn-settings-battery') as HTMLButtonElement | null;
   if (statusEl) {
      statusEl.textContent = isOptimized ? 'Status: Optimized (May sleep in background)' : 'Status: Unrestricted (Optimal)';
      statusEl.style.color = isOptimized ? 'var(--warning, #ff9800)' : 'var(--success, #4caf50)';
   }
   if (btn) {
      btn.textContent = isOptimized ? 'Set Unrestricted Battery' : 'Open Battery Settings';
   }
}

(window as any).updateBatterySettingsUi = updateBatterySettingsUi;

let batteryPollTimer: number | null = null;
function pollBatterySettings(): void {
   if (batteryPollTimer !== null) clearInterval(batteryPollTimer);
   let count = 0;
   const initialOptimized = (window as any).Android?.isBatteryOptimized?.() ?? true;
   batteryPollTimer = window.setInterval(() => {
      count++;
      updateBatterySettingsUi();
      const currentOptimized = (window as any).Android?.isBatteryOptimized?.() ?? true;
      if (currentOptimized !== initialOptimized || count > 30) {
         if (batteryPollTimer !== null) {
            clearInterval(batteryPollTimer);
            batteryPollTimer = null;
         }
      }
   }, 500);
}

document.getElementById('btn-settings-battery')?.addEventListener('click', () => {
   (window as any).Android?.openBatterySettings();
   pollBatterySettings();
});

window.addEventListener('focus', () => {
   updateBatterySettingsUi();
});

document.addEventListener('visibilitychange', () => {
   if (document.visibilityState === 'visible') {
      updateBatterySettingsUi();
   }
});

const quotaInput = document.getElementById('settings-storage-quota') as HTMLInputElement | null;
if (quotaInput) {
   quotaInput.addEventListener('change', async () => {
      const mb = parseFloat(quotaInput.value);
      const bytes = isNaN(mb) || mb <= 0 ? 0 : Math.round(mb * 1024 * 1024);
      try {
         await graffiti.setQuota(bytes);
      } catch (e) {
         alert(`Failed to save quota: ${(e as Error).message}`);
      }
   });
}

// ── Portable Messages Import in Storage Settings ──────────────────────────────
const storageImportBtn = document.getElementById('btn-storage-import');
const storageImportInput = document.getElementById('input-storage-import') as HTMLInputElement | null;
if (storageImportBtn && storageImportInput) {
   storageImportBtn.addEventListener('click', () => storageImportInput.click());
   storageImportInput.addEventListener('change', async () => {
      const file = storageImportInput.files?.[0];
      if (!file) return;
      try {
         const res = await graffiti.importMessages(file);
         if (res.ok) {
            alert(`Successfully imported ${res.imported} message(s) (${res.skipped} skipped, ${res.peers} peer(s) imported).`);
            await loadStorageInfo();
         } else {
            alert(`Import failed: ${res.error || 'Unknown error'}`);
         }
      } catch (e) {
         alert(`Import failed: ${(e as Error).message}`);
      } finally {
         storageImportInput.value = '';
      }
   });
}
