import { useState } from 'react';
import { Server, Plus, KeyRound, Cloud, CloudOff, TriangleAlert, Upload, Copy, PauseCircle, PlayCircle, Ban, ListChecks } from 'lucide-react';
import { PageHeader, Card, Kpi, Badge, Button, Async, Empty, Checkbox } from '../components/ui.jsx';
import { FormModal, Modal, Field, TextInput, SelectInput, useToast } from '../components/feedback.jsx';
import { useApi, useInterval } from '../api/hooks.js';
import { post, put } from '../api/client.js';
import { ago, date, dateTime, isoDay, num } from '../lib/format.js';

const STATUS = { ACTIVE: ['green', 'Active'], SUSPENDUE: ['orange', 'Suspendue'], REVOQUEE: ['gray', 'Révoquée'] };
const NODE = { EN_LIGNE: ['green', 'En ligne'], HORS_LIGNE: ['orange', 'Hors ligne'], JAMAIS: ['gray', 'Pas encore installée'] };

/** Choix des modules facultatifs (Exploitation toujours inclus). */
function ModulePicker({ catalog, value, onChange }) {
  return (
    <div className="stack" style={{ gap: 6 }}>
      {catalog.map((m) => (
        <label key={m.code} className="row" style={{ gap: 10, alignItems: 'flex-start', border: '1px solid var(--border)', borderRadius: 8,
          padding: '8px 10px', cursor: m.core ? 'default' : 'pointer', background: m.core || value.includes(m.code) ? 'var(--primary-50)' : undefined }}>
          <Checkbox checked={m.core || value.includes(m.code)} onChange={(v) => !m.core && onChange(v ? [...value, m.code] : value.filter((x) => x !== m.code))} />
          <span style={{ lineHeight: 1.3 }}>
            <span className="strong" style={{ fontSize: 13.5 }}>{m.label}</span>
            {m.core && <Badge tone="blue" style={{ marginLeft: 6 }}>Toujours inclus</Badge>}
            {m.online && <Badge tone="gray" style={{ marginLeft: 6 }}>En ligne</Badge>}
            <span className="muted" style={{ display: 'block', fontSize: 12 }}>{m.description}</span>
          </span>
        </label>
      ))}
    </div>
  );
}

/** Clé affichée une seule fois, avec la configuration de l'application de la station. */
function KeyModal({ data, onClose }) {
  const notify = useToast();
  const env = Object.entries(data.install || {}).map(([k, v]) => `${k}=${v}`).join('\n');
  const copy = (text) => navigator.clipboard?.writeText(text).then(() => notify('Copié'));
  return (
    <Modal title={`Clé de licence · ${data.stationName}`} onClose={onClose} footer={<Button variant="primary" onClick={onClose}>J'ai noté la clé</Button>}>
      <div className="muted" style={{ fontSize: 13 }}>Cette clé n'est affichée qu'une fois. Elle se saisit à l'installation de l'application de la station.</div>
      <div className="row" style={{ gap: 8, marginTop: 12, background: 'var(--surface-2)', borderRadius: 10, padding: '12px 14px' }}>
        <KeyRound size={18} color="var(--primary)" />
        <span className="num strong" style={{ fontSize: 17, letterSpacing: '.04em', flex: 1 }}>{data.key}</span>
        <Button size="sm" icon={Copy} onClick={() => copy(data.key)}>Copier</Button>
      </div>
      <div className="section-label" style={{ marginTop: 14 }}>Configuration de l'application de la station</div>
      <pre style={{ background: 'var(--surface-2)', borderRadius: 8, padding: 10, fontSize: 12, whiteSpace: 'pre-wrap' }}>{env}</pre>
      <Button size="sm" icon={Copy} onClick={() => copy(env)}>Copier la configuration</Button>
    </Modal>
  );
}

function NewLicence({ data, onClose, onDone }) {
  const notify = useToast();
  const [f, setF] = useState({ stationId: String(data.availableStations[0]?.id || ''), validUntil: isoDay(new Date(Date.now() + 365 * 86400000)), note: '',
    modules: data.modules.filter((m) => !m.core).map((m) => m.code) });
  const set = (k) => (v) => setF((x) => ({ ...x, [k]: v }));
  return (
    <FormModal title="Nouvelle licence d'application station" submitLabel="Émettre la licence" wide onClose={onClose} onSubmit={async () => {
      const r = await post('/station-licences', { ...f, stationId: Number(f.stationId) });
      notify('Licence émise');
      onDone(r);
    }}>
      {data.availableStations.length === 0 ? <Empty>Toutes les stations ont déjà une licence</Empty> : (
        <>
          <div className="form-grid">
            <Field label="Station"><SelectInput value={f.stationId} onChange={set('stationId')}
              options={data.availableStations.map((s) => ({ value: String(s.id), label: `${s.name} (${s.code}) · ${s.type === 'GERANCE_LIBRE' ? 'gérance libre' : 'succursale'}` }))} /></Field>
            <Field label="Valable jusqu'au"><TextInput type="date" value={f.validUntil} onChange={set('validUntil')} required /></Field>
            <Field label="Note" full><TextInput value={f.note} onChange={set('note')} placeholder="Gérant, contrat, conditions…" /></Field>
          </div>
          <div className="section-label" style={{ marginTop: 14 }}>Modules</div>
          <ModulePicker catalog={data.modules} value={f.modules} onChange={set('modules')} />
        </>
      )}
    </FormModal>
  );
}

function EditLicence({ licence, catalog, onClose, onDone }) {
  const notify = useToast();
  const [modules, setModules] = useState(licence.modules || []);
  const [validUntil, setValidUntil] = useState(licence.validUntil);
  return (
    <FormModal title={`Licence · ${licence.stationName}`} wide onClose={onClose} onSubmit={async () => {
      await put(`/station-licences/${licence.id}`, { modules, validUntil });
      notify('Licence modifiée · appliquée à la station à sa prochaine connexion');
      onDone();
    }}>
      <div className="form-grid"><Field label="Valable jusqu'au"><TextInput type="date" value={validUntil} onChange={setValidUntil} required /></Field></div>
      <div className="section-label" style={{ marginTop: 14 }}>Modules</div>
      <ModulePicker catalog={catalog} value={modules} onChange={setModules} />
    </FormModal>
  );
}

function Errors({ id, onClose }) {
  const d = useApi(`/station-licences/${id}`);
  return (
    <Modal title="Synchronisation : changements refusés" wide onClose={onClose}>
      <Async state={d}>
        {(l) => (l.errors.length === 0 ? <Empty>Aucun changement refusé</Empty> : (
          <div className="table-wrap"><table className="table">
            <thead><tr><th>Date</th><th>Sens</th><th>Table</th><th>Message</th></tr></thead>
            <tbody>{l.errors.map((e) => (
              <tr key={e.id}><td className="muted num">{dateTime(e.at)}</td><td>{e.direction === 'MONTANT' ? 'Station → central' : 'Central → station'}</td>
                <td>{e.tbl}</td><td style={{ fontSize: 12.5 }}>{e.message}</td></tr>
            ))}</tbody>
          </table></div>
        ))}
      </Async>
    </Modal>
  );
}

export default function AppsStation() {
  const notify = useToast();
  const list = useApi('/station-licences');
  const [modal, setModal] = useState(null);
  useInterval(() => list.reload(), 10_000);
  const items = list.data?.items || [];
  const active = items.filter((l) => l.status !== 'REVOQUEE');
  const run = async (fn, msg) => {
    try {
      const r = await fn();
      if (msg) notify(msg);
      list.reload();
      return r;
    } catch (e) {
      notify(e.message, 'error');
      return null;
    }
  };
  const reason = (label) => {
    const r = window.prompt(label);
    return r && r.trim() ? r.trim() : null;
  };

  return (
    <>
      <PageHeader title="Applications station"
        subtitle="Chaque station peut avoir sa propre application : elle travaille même sans connexion et se synchronise avec le central. La licence ouvre les modules."
        actions={<Button variant="primary" icon={Plus} disabled={!list.data} onClick={() => setModal({ type: 'new' })}>Nouvelle licence</Button>} />

      <div className="grid g4 mb20">
        <Kpi icon={Server} label="Licences actives" value={num(active.filter((l) => l.status === 'ACTIVE').length)}
          foot={`${num(active.filter((l) => l.status === 'SUSPENDUE').length)} suspendue(s)`} />
        <Kpi icon={Cloud} tone="green" label="Applications en ligne" value={num(active.filter((l) => l.nodeStatus === 'EN_LIGNE').length)}
          foot={`${num(active.filter((l) => l.nodeStatus === 'HORS_LIGNE').length)} hors ligne · ${num(active.filter((l) => l.nodeStatus === 'JAMAIS').length)} à installer`} />
        <Kpi icon={Upload} tone="navy" label="Opérations en attente" value={num(active.reduce((t, l) => t + (l.pendingUp || 0), 0))}
          foot="dans les stations, pas encore reçues" />
        <Kpi icon={TriangleAlert} tone="orange" label="Changements refusés" value={num(active.reduce((t, l) => t + (l.errors24h || 0), 0))}
          foot="sur 24 heures" />
      </div>

      <Card>
        <Async state={list}>
          {(d) => (d.items.length === 0 ? <Empty>Aucune licence : émettez-en une pour installer l'application d'une station</Empty> : (
            <div className="table-wrap"><table className="table">
              <thead><tr><th>Station</th><th>Licence</th><th>Modules</th><th>Application</th><th>Synchronisation</th><th className="r">Actions</th></tr></thead>
              <tbody>{d.items.map((l) => {
                const [tone, label] = STATUS[l.status] || ['gray', l.status];
                const [ntone, nlabel] = NODE[l.nodeStatus] || ['gray', l.nodeStatus];
                const optional = d.modules.filter((m) => !m.core);
                return (
                  <tr key={l.id} style={{ opacity: l.status === 'REVOQUEE' ? 0.55 : 1 }}>
                    <td>
                      <div className="strong">{l.stationName}</div>
                      <div className="cell-sub">{l.stationCode} · {l.stationType === 'GERANCE_LIBRE' ? 'Gérance libre' : 'Succursale'}{l.managerName ? ` · ${l.managerName}` : ''}</div>
                    </td>
                    <td>
                      <Badge tone={l.expired ? 'red' : tone}>{l.expired ? 'Expirée' : label}</Badge>
                      <div className="cell-sub">jusqu'au {date(l.validUntil)} · <span className="num">{l.keyPrefix}…</span></div>
                      {l.statusReason && l.status !== 'ACTIVE' && <div className="cell-sub">{l.statusReason}</div>}
                    </td>
                    <td style={{ maxWidth: 260 }}>
                      <div className="row" style={{ gap: 4, flexWrap: 'wrap' }}>
                        <Badge tone="blue">Exploitation</Badge>
                        {optional.filter((m) => (l.modules || []).includes(m.code)).map((m) => <Badge key={m.code} tone="green">{m.label}</Badge>)}
                      </div>
                    </td>
                    <td>
                      <Badge tone={ntone} dot>{nlabel}</Badge>
                      <div className="cell-sub">{l.lastSeenAt ? `vue ${ago(l.lastSeenAt)}` : '—'}{l.appVersion ? ` · v${l.appVersion}` : ''}</div>
                    </td>
                    <td>
                      <div className="num">{num(l.received)} reçus{l.pendingUp ? ` · ${num(l.pendingUp)} en attente` : ''}</div>
                      <div className="cell-sub">{l.lastPushAt ? `dernier envoi ${ago(l.lastPushAt)}` : 'aucun envoi'}
                        {l.errors24h > 0 && <> · <button className="link-more" style={{ color: 'var(--red)' }} onClick={() => setModal({ type: 'errors', id: l.id })}>{l.errors24h} refus</button></>}</div>
                    </td>
                    <td className="r">
                      {l.status !== 'REVOQUEE' && (
                        <span className="row" style={{ gap: 6, justifyContent: 'flex-end', flexWrap: 'wrap' }}>
                          <Button size="sm" icon={ListChecks} onClick={() => setModal({ type: 'edit', licence: l })}>Modules</Button>
                          {l.status === 'ACTIVE'
                            ? <Button size="sm" icon={PauseCircle} title="Suspendre" onClick={() => { const r = reason('Motif de la suspension :'); if (r) run(() => post(`/station-licences/${l.id}/suspend`, { reason: r }), 'Licence suspendue'); }} />
                            : <Button size="sm" icon={PlayCircle} title="Réactiver" onClick={() => run(() => post(`/station-licences/${l.id}/reactivate`), 'Licence réactivée')} />}
                          <Button size="sm" icon={KeyRound} title="Nouvelle clé" onClick={async () => {
                            if (!window.confirm(`Nouvelle clé pour ${l.stationName} ? L'ancienne ne fonctionnera plus.`)) return;
                            const r = await run(() => post(`/station-licences/${l.id}/regenerate-key`));
                            if (r) setModal({ type: 'key', data: r });
                          }} />
                          <Button size="sm" icon={Ban} title="Révoquer" onClick={() => { const r = reason(`Révoquer la licence de ${l.stationName} ? L'application ne pourra plus se synchroniser. Motif :`); if (r) run(() => post(`/station-licences/${l.id}/revoke`, { reason: r }), 'Licence révoquée'); }} />
                        </span>
                      )}
                    </td>
                  </tr>
                );
              })}</tbody>
            </table></div>
          ))}
        </Async>
      </Card>
      <div className="muted" style={{ fontSize: 13, marginTop: 12 }}>
        <CloudOff size={13} style={{ verticalAlign: '-2px' }} /> Sans connexion, l'application d'une station continue de vendre en espèces et en mobile money ; les paiements par carte,
        les recharges et la consultation des cartes demandent le central. Ses opérations partent dès le retour du réseau.
      </div>

      {modal?.type === 'new' && <NewLicence data={list.data} onClose={() => setModal((m) => (m?.type === 'new' ? null : m))} onDone={(r) => { list.reload(); setModal({ type: 'key', data: r }); }} />}
      {modal?.type === 'edit' && <EditLicence licence={modal.licence} catalog={list.data.modules} onClose={() => setModal(null)} onDone={() => { setModal(null); list.reload(); }} />}
      {modal?.type === 'key' && <KeyModal data={modal.data} onClose={() => setModal(null)} />}
      {modal?.type === 'errors' && <Errors id={modal.id} onClose={() => setModal(null)} />}
    </>
  );
}
