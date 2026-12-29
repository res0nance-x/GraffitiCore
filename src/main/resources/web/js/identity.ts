import {graffiti, IdentityEntry, PeerEntry} from './graffiti-api.js';
import {buildTable, TableItem} from './table.js';
import {showDialog} from './dialog.js';
import {onSectionShow} from './app.js';

const identitiesTable = document.getElementById('identities') as HTMLTableElement;
const peersTable = document.getElementById('peers') as HTMLTableElement;

export async function refreshIdentities(): Promise<void> {
   if (!identitiesTable) return;
   const [{identities}, node] = await Promise.all([
      graffiti.listIdentities(),
      graffiti.nodeInfo(),
   ]);
   buildTable(identitiesTable, identities, {
      nodeKey: node.peerKey,
      onAddToPeers: async (item: IdentityEntry) => {
         try {
            await graffiti.identityToPeer(item.key);
            await refreshPeers();
         } catch (err) {
            alert(`Add to peers failed: ${(err as Error).message}`);
         }
      },
      onTogglePersist: async (item: IdentityEntry) => {
         try {
            await graffiti.setIdentityPersistence(item.key, true);
            await refreshIdentities();
         } catch (err) {
            alert(`Persistence update failed: ${(err as Error).message}`);
         }
      },
      onToggleIgnore: async (item: TableItem) => {
         try {
            await graffiti.setIdentityIgnored(item.key, !item.ignored);
            await refreshIdentities();
         } catch (err) {
            alert(`Relay setting update failed: ${(err as Error).message}`);
         }
      },
      onExport: (item: IdentityEntry) => {
         void promptAndExportIdentity(item);
      },
      onRemove: async (item: TableItem) => {
         const iden = item as IdentityEntry;
         if (iden.key === node.peerKey) {
            alert("Cannot remove the server node identity.");
            return;
         }
         if (!confirm(`Remove identity "${iden.name}"? This cannot be undone.`)) return;
         try {
            await graffiti.removeIdentity(iden.key);
            await refreshIdentities();
         } catch (err) {
            alert(`Remove failed: ${(err as Error).message}`);
         }
      },
   });
}

export async function refreshPeers(): Promise<void> {
   if (!peersTable) return;
   const {peers} = await graffiti.listPeers();
   buildTable(peersTable, peers, {
      onToggleIgnore: async (item: TableItem) => {
         try {
            await graffiti.setIdentityIgnored(item.key, !item.ignored);
            await refreshPeers();
         } catch (err) {
            alert(`Relay setting update failed: ${(err as Error).message}`);
         }
      },
      onRemove: async (item: PeerEntry) => {
         if (!confirm(`Remove peer "${item.name}"?`)) return;
         try {
            await graffiti.removePeer(item.key);
            await refreshPeers();
         } catch (err) {
            alert(`Remove failed: ${(err as Error).message}`);
         }
      },
      onExport: (item: PeerEntry) => graffiti.exportPeer(item.key),
   });
}

export async function refresh(): Promise<void> {
   await Promise.all([refreshIdentities(), refreshPeers(), refreshWhitelist()]);
}

// ── Create / Export / Import Identity (.gsk) ─────────────────────────────────

export async function promptAndExportIdentity(item: IdentityEntry): Promise<void> {
   const data = await showDialog({
      title: `Export ${item.name} (.gsk)`,
      templateId: 'tpl-gsk-export',
      confirmLabel: 'Export .gsk'
   });
   if (!data) return;
   const password = data.password || '';
   const confirmPassword = data.confirmPassword || '';
   if (!password) {
      alert('A passphrase is required.');
      return;
   }
   if (password !== confirmPassword) {
      alert('Passphrases do not match.');
      return;
   }
   try {
      await graffiti.exportIdentity(item.key, password, (data.label || '').trim());
   } catch (err) {
      alert(`Export failed: ${(err as Error).message}`);
   }
}

export async function promptAndImportGskFile(file: File): Promise<void> {
   const data = await showDialog({
      title: `Import ${file.name}`,
      templateId: 'tpl-gsk-import',
      confirmLabel: 'Import'
   });
   if (!data) return;
   const password = data.password || '';
   if (!password) {
      alert('A passphrase is required.');
      return;
   }
   const persistent = data.saveOnDevice === 'on';
   try {
      const res = await graffiti.importIdentity(file, password, persistent);
      await refreshIdentities();
      const labelNote = res.label ? ` (${res.label})` : '';
      alert(`Imported identity ${res.name}${labelNote}.`);
   } catch (err) {
      alert(`Import failed: ${(err as Error).message}`);
   }
}

document.getElementById('create-identity')?.addEventListener('click', async () => {
   const data = await showDialog({
      title: 'Create Identity',
      templateId: 'tpl-identity-create',
      confirmLabel: 'Create'
   });
   if (!data) return;
   try {
      await graffiti.createIdentity(true);
      await refreshIdentities();
   } catch (err) {
      alert(`Create identity failed: ${(err as Error).message}`);
   }
});

document.getElementById('import-identity')?.addEventListener('click', () => {
   (document.getElementById('import-identity-file') as HTMLInputElement)?.click();
});

document.getElementById('import-identity-file')?.addEventListener('change', async (e: Event) => {
   const input = e.target as HTMLInputElement;
   const file = input.files?.[0];
   if (!file) return;
   try {
      await promptAndImportGskFile(file);
   } finally {
      input.value = '';
   }
});

const identitySection = document.getElementById('section-identity');
identitySection?.addEventListener('dragover', (e: DragEvent) => {
   if (e.dataTransfer?.types.includes('Files')) {
      e.preventDefault();
   }
});
identitySection?.addEventListener('drop', async (e: DragEvent) => {
   const file = e.dataTransfer?.files?.[0];
   if (!file || !file.name.toLowerCase().endsWith('.gsk')) return;
   e.preventDefault();
   await promptAndImportGskFile(file);
});

// ── Import Peer ───────────────────────────────────────────────────────────────

document.getElementById('import-peer')?.addEventListener('click', () => {
   (document.getElementById('import-peer-file') as HTMLInputElement)?.click();
});

document.getElementById('import-peer-file')?.addEventListener('change', async (e: Event) => {
   const input = e.target as HTMLInputElement;
   const file = input.files?.[0];
   if (!file) return;
   try {
      await graffiti.importPeer(file);
      await refreshPeers();
   } catch (err) {
      alert(`Import failed: ${(err as Error).message}`);
   } finally {
      input.value = '';
   }
});

// ── Whitelist Toggle ─────────────────────────────────────────────────────────

const whitelistToggle = document.getElementById('whitelist-toggle') as HTMLInputElement | null;

export async function refreshWhitelist(): Promise<void> {
   if (!whitelistToggle) return;
   try {
      const res = await graffiti.getWhitelist();
      whitelistToggle.checked = res.enabled;
   } catch (_: unknown) {}
}

whitelistToggle?.addEventListener('change', async () => {
   try {
      await graffiti.setWhitelist(whitelistToggle.checked);
   } catch (err) {
      alert(`Failed to update whitelist: ${(err as Error).message}`);
      await refreshWhitelist();
   }
});

export async function applyContactsState(identities: IdentityEntry[], peers: PeerEntry[]): Promise<void> {
   if (identitiesTable) {
      try {
         const node = await graffiti.nodeInfo();
         buildTable(identitiesTable, identities, {
            nodeKey: node.peerKey,
            onAddToPeers: async (item: IdentityEntry) => {
               try {
                  await graffiti.identityToPeer(item.key);
               } catch (err) {
                  alert(`Add to peers failed: ${(err as Error).message}`);
               }
            },
            onTogglePersist: async (item: IdentityEntry) => {
               try {
                  await graffiti.setIdentityPersistence(item.key, true);
               } catch (err) {
                  alert(`Persistence update failed: ${(err as Error).message}`);
               }
            },
            onToggleIgnore: async (item: TableItem) => {
               try {
                  await graffiti.setIdentityIgnored(item.key, !item.ignored);
               } catch (err) {
                  alert(`Relay setting update failed: ${(err as Error).message}`);
               }
            },
            onExport: (item: IdentityEntry) => {
               void promptAndExportIdentity(item);
            },
            onRemove: async (item: TableItem) => {
               const iden = item as IdentityEntry;
               if (iden.key === node.peerKey) {
                  alert("Cannot remove the server node identity.");
                  return;
               }
               if (!confirm(`Remove identity "${iden.name}"? This cannot be undone.`)) return;
               try {
                  await graffiti.removeIdentity(iden.key);
               } catch (err) {
                  alert(`Remove failed: ${(err as Error).message}`);
               }
            },
         });
      } catch (e) {
         console.warn('Failed to render identities table:', e);
      }
   }
   if (peersTable) {
      buildTable(peersTable, peers, {
         onToggleIgnore: async (item: TableItem) => {
            try {
               await graffiti.setIdentityIgnored(item.key, !item.ignored);
            } catch (err) {
               alert(`Relay setting update failed: ${(err as Error).message}`);
            }
         },
         onRemove: async (item: PeerEntry) => {
            if (!confirm(`Remove peer "${item.name}"?`)) return;
            try {
               await graffiti.removePeer(item.key);
            } catch (err) {
               alert(`Remove failed: ${(err as Error).message}`);
            }
         },
         onExport: (item: PeerEntry) => graffiti.exportPeer(item.key),
      });
   }
}

export function applyWhitelistState(enabled: boolean): void {
   if (whitelistToggle) {
      whitelistToggle.checked = enabled;
   }
}

onSectionShow('section-identity', refresh);
