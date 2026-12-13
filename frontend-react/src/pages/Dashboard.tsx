import { createContext, useContext, useEffect, useMemo, useRef, useState, type FormEvent, type ReactNode } from "react";
import {
  ArrowDownLeft, ArrowLeft, ArrowRight, BookOpen, Check, ChevronDown, FileText,
  Inbox, LogOut, Mail, Plus, Search, Settings, Shield, UserPlus, Users, X
} from "lucide-react";
import { Link, NavLink, Outlet, useLocation, useNavigate, useSearchParams } from "react-router-dom";
import { useAuth } from "../contexts/AuthContext";
import { api } from "../lib/api";
import { supabase } from "../lib/supabase";

type Role = "owner" | "admin" | "agent" | "viewer";
type InvitationRole = Exclude<Role, "owner">;
type Organization = { id: string; name: string; role?: Role; created_at?: string };
type Conversation = {
  id: string;
  channel: string;
  external_id: string;
  contact_name: string;
  status: string;
  human_takeover: boolean;
  updated_at: string;
};
type Message = {
  id: string;
  role: string;
  content: string;
  created_at: string;
  delivery_status: string | null;
  delivery_error: string | null;
};
type SearchResult = { id: string; title: string; excerpt: string };
type Member = { user_id: string; email: string | null; role: Role; created_at: string };
type WorkspaceValue = {
  token: string;
  organization: Organization | null;
  organizationId: string;
  organizations: Organization[];
  loading: boolean;
  error: string;
  notice: string;
  setError: (message: string) => void;
  setNotice: (message: string) => void;
  setOrganizationId: (id: string) => void;
  refreshOrganizations: () => Promise<void>;
  setOrganization: (organization: Organization) => void;
};

const WorkspaceContext = createContext<WorkspaceValue | null>(null);

function useWorkspace() {
  const context = useContext(WorkspaceContext);
  if (!context) throw new Error("Workspace pages must be rendered inside DashboardLayout.");
  return context;
}

function errorText(cause: unknown) {
  return cause instanceof Error ? cause.message : "Ocurrió un error inesperado. Inténtalo de nuevo.";
}

function roleLabel(role?: string) {
  const labels: Record<string, string> = { owner: "propietario", admin: "administrador", agent: "agente", viewer: "solo lectura" };
  return labels[role ?? ""] ?? role;
}

function isRole(value: string): value is Role {
  return ["owner", "admin", "agent", "viewer"].includes(value);
}

function isInvitationRole(value: string): value is InvitationRole {
  return value === "admin" || value === "agent" || value === "viewer";
}

function DashboardLayout() {
  const { session } = useAuth();
  const token = session?.access_token ?? "";
  const [organizations, setOrganizations] = useState<Organization[]>([]);
  const [organizationId, setOrganizationIdState] = useState("");
  const [organization, setOrganization] = useState<Organization | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const navigate = useNavigate();
  const location = useLocation();
  const isInvitationRoute = location.pathname === "/invite";

  async function refreshOrganizations() {
    const items = await api<Organization[]>("/api/organizations", token);
    setOrganizations(items);
    setOrganizationIdState((current) => {
      const saved = window.localStorage.getItem(`omnisupport.active-org:${session?.user.id}`);
      if (items.some((item) => item.id === current)) return current;
      if (saved && items.some((item) => item.id === saved)) return saved;
      return items[0]?.id ?? "";
    });
  }

  function setOrganizationId(id: string) {
    setOrganizationIdState(id);
    if (session?.user.id) window.localStorage.setItem(`omnisupport.active-org:${session.user.id}`, id);
    setNotice("");
    setError("");
  }

  useEffect(() => {
    let active = true;
    if (!token) return;
    setLoading(true);
    void api<Organization[]>("/api/organizations", token).then((items) => {
      if (!active) return;
      setOrganizations(items);
      const saved = window.localStorage.getItem(`omnisupport.active-org:${session?.user.id}`);
      const selected = items.some((item) => item.id === saved) ? saved! : items[0]?.id ?? "";
      setOrganizationIdState(selected);
      if (selected && session?.user.id) window.localStorage.setItem(`omnisupport.active-org:${session.user.id}`, selected);
    }).catch((cause: unknown) => {
      if (active) setError(errorText(cause));
    }).finally(() => {
      if (active) setLoading(false);
    });
    return () => { active = false; };
  }, [token, session?.user.id]);

  useEffect(() => {
    let active = true;
    setOrganization(null);
    if (!organizationId || !token) return;
    void api<Organization>(`/api/organizations/${organizationId}`, token).then((data) => {
      if (active) setOrganization(data);
    }).catch((cause: unknown) => {
      if (active) setError(errorText(cause));
    });
    return () => { active = false; };
  }, [organizationId, token]);

  useEffect(() => {
    if (!notice) return;
    const timeout = window.setTimeout(() => setNotice(""), 5000);
    return () => window.clearTimeout(timeout);
  }, [notice]);

  const value = useMemo<WorkspaceValue>(() => ({
    token, organization, organizationId, organizations, loading, error, notice, setError, setNotice,
    setOrganizationId, refreshOrganizations, setOrganization
  }), [token, organization, organizationId, organizations, loading, error, notice]);

  async function signOut() {
    if (!supabase) return;
    setError("");
    try {
      const { error: signOutError } = await supabase.auth.signOut();
      if (signOutError) setError(signOutError.message);
      else navigate("/login", { replace: true });
    } catch (cause) {
      setError(errorText(cause));
    }
  }

  const displayName = session?.user.user_metadata.full_name || session?.user.email || "Cuenta";
  const initial = displayName[0]?.toUpperCase() ?? "U";

  return <WorkspaceContext.Provider value={value}>
    <div className="workspace-shell">
      <aside className="workspace-sidebar">
        <Link to="/app" className="brand"><span className="brand-mark">O</span><span>OmniSupport<small>AI workspace</small></span></Link>
        <div className="sidebar-section-label">ESPACIO DE TRABAJO</div>
        {organizations.length > 0 && <label className="workspace-select-wrap">
          <span className="sr-only">Active organization</span>
          <select value={organizationId} onChange={(event) => setOrganizationId(event.target.value)} aria-label="Active organization">
            {organizations.map((item) => <option value={item.id} key={item.id}>{item.name}</option>)}
          </select><ChevronDown size={14} />
        </label>}
        <nav className="workspace-nav" aria-label="Navegación del espacio de trabajo">
          <span className="nav-caption">SOPORTE</span>
          <NavLink to="/app/inbox" className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}><Inbox size={17} /> Conversaciones</NavLink>
          <NavLink to="/app/knowledge" className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}><BookOpen size={17} /> Conocimiento</NavLink>
          <span className="nav-caption nav-caption-spaced">ORGANIZACIÓN</span>
          <NavLink to="/app/members" className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}><Users size={17} /> Miembros</NavLink>
          <NavLink to="/app/settings" className={({ isActive }) => `nav-item ${isActive ? "active" : ""}`}><Settings size={17} /> Configuración</NavLink>
        </nav>
        <div className="sidebar-bottom">
          <div className="account-row"><span className="account-avatar">{initial}</span><span className="account-meta"><strong>{displayName}</strong><small>{session?.user.email}</small></span>
            <button className="icon-button signout-button" onClick={() => { void signOut(); }} aria-label="Cerrar sesión"><LogOut size={16} /></button>
          </div>
        </div>
      </aside>
      <main className="workspace-main">
        <header className="workspace-topbar">
          <div className="breadcrumb"><span>Espacio de trabajo</span><ArrowRight size={13} /><strong>{organization?.name ?? "Organización"}</strong></div>
          {organization && <span className="role-tag"><Shield size={13} /> {roleLabel(organization.role)}</span>}
        </header>
        <div className="workspace-content">
          {error && <div className="notice error-notice" role="alert">{error}<button className="notice-close" onClick={() => setError("")} aria-label="Cerrar error"><X size={15} /></button></div>}
          {notice && <div className="notice success-notice" role="status"><Check size={15} />{notice}<button className="notice-close" onClick={() => setNotice("")} aria-label="Cerrar aviso"><X size={15} /></button></div>}
          {loading && !isInvitationRoute ? <div className="center-state"><span className="spinner" />Cargando tus organizaciones…</div>
            : isInvitationRoute ? <Outlet />
              : organizations.length === 0 ? <CreateOrganization />
                : organization ? <Outlet /> : <div className="center-state"><span className="spinner" />Cargando el espacio de trabajo…</div>}
        </div>
      </main>
    </div>
  </WorkspaceContext.Provider>;
}

function CreateOrganization() {
  const { token, setOrganization, setNotice, refreshOrganizations } = useWorkspace();
  const [name, setName] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setBusy(true);
    setError("");
    try {
      const created = await api<Organization>("/api/organizations", token, {
        method: "POST",
        body: JSON.stringify({ name: name.trim() })
      });
      await refreshOrganizations();
      setOrganization({ ...created, role: "owner" });
      setName("");
      setNotice("La organización está lista. Ahora eres su propietario.");
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  return <section className="welcome-panel">
    <span className="eyebrow"><span className="eyebrow-rule" /> EL ESPACIO DE TU EQUIPO</span>
    <h1>Un lugar para que<br />tu equipo <em>empiece.</em></h1>
    <p>Crea una organización para reunir conversaciones, conocimiento y equipo de soporte. Serás su propietario.</p>
    <form className="organization-create-form" onSubmit={submit}>
      <label htmlFor="organization-name">Nombre de la empresa o del equipo</label>
      <div className="form-row"><input id="organization-name" value={name} onChange={(event) => setName(event.target.value)} maxLength={160} placeholder="p. ej., Estudio Norte" required />
        <button className="button button-dark" disabled={busy}>{busy ? "Creando…" : "Crear espacio"} <ArrowRight size={15} /></button></div>
      {error && <div className="inline-notice error-notice" role="alert">{error}</div>}
    </form>
    <span className="welcome-footnote"><Shield size={14} /> Los datos de la organización solo están disponibles para sus miembros.</span>
  </section>;
}

function PageHeader({ eyebrow, title, description, actions }: { eyebrow: string; title: string; description: string; actions?: ReactNode }) {
  return <div className="page-header"><div><span className="eyebrow">{eyebrow}</span><h1>{title}</h1><p>{description}</p></div>{actions && <div className="page-header-actions">{actions}</div>}</div>;
}

export function InboxPage() {
  const { token, organizationId, organization, setError } = useWorkspace();
  const [conversations, setConversations] = useState<Conversation[]>([]);
  const [selectedId, setSelectedId] = useState("");
  const [messages, setMessages] = useState<Message[]>([]);
  const [reply, setReply] = useState("");
  const [loading, setLoading] = useState(true);
  const [sending, setSending] = useState(false);
  const pendingDeliveryKey = useRef<{ conversationId: string; key: string } | null>(null);
  const canReply = organization?.role !== "viewer";

  async function loadConversations() {
    const data = await api<Conversation[]>(`/api/organizations/${organizationId}/conversations`, token);
    setConversations(data);
    setSelectedId((current) => data.some((item) => item.id === current) ? current : data[0]?.id ?? "");
  }

  useEffect(() => {
    let active = true;
    setLoading(true);
    void api<Conversation[]>(`/api/organizations/${organizationId}/conversations`, token).then((data) => {
      if (!active) return;
      setConversations(data);
      setSelectedId((current) => data.some((item) => item.id === current) ? current : data[0]?.id ?? "");
    }).catch((cause: unknown) => {
      if (active) setError(errorText(cause));
    }).finally(() => {
      if (active) setLoading(false);
    });
    return () => { active = false; };
  }, [token, organizationId, setError]);

  useEffect(() => {
    let active = true;
    setMessages([]);
    if (!selectedId) return;
    void api<Message[]>(`/api/organizations/${organizationId}/conversations/${selectedId}/messages`, token).then((data) => {
      if (active) setMessages(data);
    }).catch((cause: unknown) => {
      if (active) setError(errorText(cause));
    });
    return () => { active = false; };
  }, [token, organizationId, selectedId, setError]);

  useEffect(() => {
    if (!selectedId || !messages.some((message) =>
      message.delivery_status === "pending" || message.delivery_status === "sending"
    )) return;

    let active = true;
    const timer = window.setTimeout(() => {
      void api<Message[]>(
        `/api/organizations/${organizationId}/conversations/${selectedId}/messages`,
        token
      ).then((updated) => {
        if (active) setMessages(updated);
      }).catch((cause: unknown) => {
        if (active) setError(errorText(cause));
      });
    }, 5000);
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, [token, organizationId, selectedId, messages, setError]);

  async function submitReply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!reply.trim() || !selectedId) return;
    setSending(true);
    setError("");
    try {
      if (pendingDeliveryKey.current?.conversationId !== selectedId) {
        pendingDeliveryKey.current = { conversationId: selectedId, key: window.crypto.randomUUID() };
      }
      await api<{ id: string; status?: string }>(
        `/api/organizations/${organizationId}/conversations/${selectedId}/messages`, token, {
        method: "POST",
        body: JSON.stringify({
          content: reply.trim(),
          deliveryKey: pendingDeliveryKey.current.key
        })
      });
      pendingDeliveryKey.current = null;
      setReply("");
      setConversations((current) => current.map((conversation) =>
        conversation.id === selectedId
          ? { ...conversation, human_takeover: true }
          : conversation
      ));
      const updated = await api<Message[]>(`/api/organizations/${organizationId}/conversations/${selectedId}/messages`, token);
      setMessages(updated);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setSending(false);
    }
  }

  async function toggleHumanTakeover(conversation: Conversation) {
    setSending(true);
    setError("");
    try {
      await api<void>(`/api/organizations/${organizationId}/conversations/${conversation.id}/human-takeover`, token, {
        method: "PATCH", body: JSON.stringify({ humanTakeover: !conversation.human_takeover })
      });
      await loadConversations();
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setSending(false);
    }
  }

  const selected = conversations.find((item) => item.id === selectedId);

  return <>
    <PageHeader eyebrow="ATENCIÓN AL CLIENTE" title="Conversaciones" description="Consulta las conversaciones de tus clientes en un solo lugar." actions={<span className="subtle-count">{conversations.length} {conversations.length === 1 ? "conversación" : "conversaciones"}</span>} />
    <section className="inbox-layout">
      <div className="surface inbox-list-panel">
        <div className="surface-heading"><div><strong>Todas las conversaciones</strong><span>Actividad más reciente</span></div></div>
        {loading ? <div className="panel-state"><span className="spinner" />Cargando conversaciones…</div>
          : conversations.length === 0 ? <div className="empty-state"><div className="empty-symbol"><Inbox size={19} /></div><h3>Tu bandeja está vacía</h3><p>Los mensajes nuevos aparecerán cuando conectes tu primer canal de soporte.</p></div>
            : <div className="conversation-list">{conversations.map((item) => <button key={item.id} className={`conversation-row ${selectedId === item.id ? "selected" : ""}`} onClick={() => setSelectedId(item.id)}>
              <span className="contact-avatar">{item.contact_name?.[0]?.toUpperCase() || item.external_id?.[0]?.toUpperCase() || "C"}</span>
              <span className="conversation-meta"><strong>{item.contact_name || item.external_id}</strong><small>{item.channel} <i /> {item.status === "open" ? "abierta" : item.status === "pending" ? "pendiente" : "cerrada"}</small></span>
              <time>{new Date(item.updated_at).toLocaleDateString()}</time>
            </button>)}</div>}
      </div>
      <div className="surface conversation-detail">
        {!selected ? <div className="empty-state detail-empty"><div className="empty-symbol"><MessageSquareTextIcon /></div><h3>Listos para conversar</h3><p>Selecciona una conversación para consultar sus mensajes y responder.</p></div>
          : <>
            <div className="detail-heading"><span className="contact-avatar">{selected.contact_name?.[0]?.toUpperCase() || "C"}</span><div><strong>{selected.contact_name || selected.external_id}</strong><span>{selected.channel} · {selected.external_id}</span></div>
              {canReply && <button className="button button-light button-small" disabled={sending} onClick={() => { void toggleHumanTakeover(selected); }}>{selected.human_takeover ? <><ArrowDownLeft size={14} /> Devolver a la IA</> : <><Shield size={14} /> Atender</>}</button>}
            </div>
            <div className="message-stream">{messages.length === 0 ? <div className="stream-empty">Todavía no hay mensajes en esta conversación.</div> : messages.map((message) => <article className={`message-bubble ${message.role}`} key={message.id}>
              <span>{message.role === "customer" ? "Cliente" : message.role === "assistant" ? "OmniSupport AI" : "Agente"} <time>{new Date(message.created_at).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}</time></span><p>{message.content}</p>
              {message.delivery_status && <small className={`delivery-status ${message.delivery_status}`} title={message.delivery_error ?? undefined}>
                WhatsApp: {message.delivery_status === "delivered" ? "entregado"
                  : message.delivery_status === "sending" ? "enviando"
                    : message.delivery_status === "pending" ? "pendiente"
                      : message.delivery_status === "cancelled" ? "cancelado" : "fallido"}
              </small>}
            </article>)}</div>
            {canReply ? <form className="reply-composer" onSubmit={submitReply}><textarea value={reply} onChange={(event) => setReply(event.target.value)} placeholder="Escribe una respuesta…" rows={2} maxLength={10000} required /><div><span>La respuesta se guardará en el historial.</span><button className="button button-dark button-small" disabled={sending || !reply.trim()}>{sending ? "Enviando…" : "Enviar respuesta"} <ArrowRight size={14} /></button></div></form>
              : <div className="read-only-note"><Shield size={14} /> Tienes acceso de solo lectura a esta conversación.</div>}
          </>}
      </div>
    </section>
  </>;
}

function MessageSquareTextIcon() {
  return <Inbox size={19} />;
}

export function KnowledgePage() {
  const { token, organizationId, organization, setError, setNotice } = useWorkspace();
  const canEdit = organization?.role === "owner" || organization?.role === "admin";
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<SearchResult[]>([]);
  const [searched, setSearched] = useState(false);
  const [title, setTitle] = useState("");
  const [content, setContent] = useState("");
  const [busy, setBusy] = useState(false);

  async function search(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!query.trim()) return;
    setBusy(true);
    setError("");
    setSearched(true);
    try {
      const found = await api<SearchResult[]>(`/api/organizations/${organizationId}/knowledge/search?q=${encodeURIComponent(query.trim())}`, token);
      setResults(found);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  async function addDocument(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setBusy(true);
    setError("");
    try {
      await api(`/api/organizations/${organizationId}/knowledge`, token, {
        method: "POST", body: JSON.stringify({ title: title.trim(), content: content.trim() })
      });
      setTitle("");
      setContent("");
      setNotice("Knowledge document added.");
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  return <>
    <PageHeader eyebrow="CONTEXTO DE LA EMPRESA" title="Conocimiento" description="Ofrece al equipo y a la IA una fuente fiable de información." />
    <div className="knowledge-layout">
      <section className="surface knowledge-search-panel">
        <div className="surface-heading"><div><strong>Buscar en el conocimiento</strong><span>Encuentra información por palabras clave</span></div><Search size={18} className="heading-icon" /></div>
        <form className="search-form" onSubmit={search}><div className="input-with-icon"><Search size={16} /><input value={query} onChange={(event) => setQuery(event.target.value)} placeholder="Busca políticas, productos o respuestas…" required /></div><button className="button button-dark button-small" disabled={busy}>{busy ? "Buscando…" : "Buscar"}</button></form>
        {!searched ? <div className="empty-state knowledge-empty"><div className="empty-symbol"><Search size={19} /></div><h3>Encuentra una respuesta</h3><p>Busca en el conocimiento del equipo para encontrar el contexto que necesitas.</p></div>
          : results.length === 0 ? <div className="empty-state knowledge-empty"><div className="empty-symbol"><FileText size={19} /></div><h3>No hay documentos coincidentes</h3><p>Prueba otra frase o añade un documento como referencia para el equipo.</p></div>
            : <div className="search-results">{results.map((result) => <article className="search-result" key={result.id}><span className="result-icon"><FileText size={15} /></span><div><strong>{result.title}</strong><p>{result.excerpt}</p></div></article>)}</div>}
      </section>
      <section className="surface knowledge-add-panel">
        <div className="surface-heading"><div><strong>Añadir un documento</strong><span>Conserva a mano las respuestas útiles</span></div><Plus size={18} className="heading-icon" /></div>
        {canEdit ? <form className="document-form" onSubmit={addDocument}>
          <label>Título del documento<input value={title} onChange={(event) => setTitle(event.target.value)} placeholder="p. ej., Devoluciones y reembolsos" maxLength={240} required /></label>
          <label>Contenido<textarea value={content} onChange={(event) => setContent(event.target.value)} placeholder="Añade la información que tu equipo debería conocer…" rows={7} maxLength={50000} required /></label>
          <button className="button button-dark button-small" disabled={busy || !title.trim() || !content.trim()}>{busy ? "Guardando…" : "Guardar documento"} <ArrowRight size={14} /></button>
        </form> : <div className="permission-note"><Shield size={16} /><span><strong>Acceso de solo lectura</strong>Solo propietarios y administradores pueden añadir o cambiar documentos.</span></div>}
        <div className="quiet-note"><Shield size={14} /> Solo los miembros de esta organización pueden ver sus documentos.</div>
      </section>
    </div>
  </>;
}

export function MembersPage() {
  const { token, organizationId, organization, setError, setNotice } = useWorkspace();
  const [members, setMembers] = useState<Member[]>([]);
  const [email, setEmail] = useState("");
  const [role, setRole] = useState<InvitationRole>("agent");
  const [inviteUrl, setInviteUrl] = useState("");
  const [inviteEmail, setInviteEmail] = useState("");
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(true);
  const actorRole = organization?.role;
  const canInvite = actorRole === "owner" || actorRole === "admin";

  async function loadMembers() {
    const data = await api<Member[]>(`/api/organizations/${organizationId}/members`, token);
    setMembers(data);
  }

  useEffect(() => {
    let active = true;
    setLoading(true);
    void api<Member[]>(`/api/organizations/${organizationId}/members`, token).then((data) => {
      if (active) setMembers(data);
    }).catch((cause: unknown) => {
      if (active) setError(errorText(cause));
    }).finally(() => {
      if (active) setLoading(false);
    });
    return () => { active = false; };
  }, [organizationId, token, setError]);

  async function invite(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setBusy(true);
    setError("");
    setInviteUrl("");
    try {
      const result = await api<{ token: string; email: string; role: Role }>(`/api/organizations/${organizationId}/invitations`, token, {
        method: "POST", body: JSON.stringify({ email: email.trim(), role })
      });
      const url = `${window.location.origin}/invite?token=${encodeURIComponent(result.token)}`;
      setInviteUrl(url);
      setInviteEmail(result.email);
      setEmail("");
      setNotice(`Se creó un enlace de invitación para ${result.email}. Compártelo únicamente con esa persona.`);
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  async function changeRole(member: Member, nextRole: Role) {
    if (nextRole === member.role) return;
    if (!window.confirm(`¿Cambiar el rol de ${roleLabel(member.role)} a ${roleLabel(nextRole)}?`)) return;
    setError("");
    try {
      await api<void>(`/api/organizations/${organizationId}/members/${member.user_id}/role`, token, {
        method: "PATCH", body: JSON.stringify({ role: nextRole })
      });
      await loadMembers();
      setNotice("Se actualizó el rol del miembro.");
    } catch (cause) {
      setError(errorText(cause));
    }
  }

  async function removeMember(member: Member) {
    const identity = member.email || member.user_id;
    if (!window.confirm(`¿Quitar a ${identity} de esta organización?`)) return;
    setError("");
    try {
      await api<void>(`/api/organizations/${organizationId}/members/${member.user_id}`, token, { method: "DELETE" });
      await loadMembers();
      setNotice("Se quitó al miembro de la organización.");
    } catch (cause) {
      setError(errorText(cause));
    }
  }

  async function copyInvitation() {
    try {
      await navigator.clipboard.writeText(inviteUrl);
      setNotice("Se copió el enlace de invitación.");
    } catch (cause) {
      setError(errorText(cause));
    }
  }

  const canManage = (member: Member) => actorRole === "owner"
    || (actorRole === "admin" && (member.role === "agent" || member.role === "viewer"));
  const nameFor = (member: Member) => member.email || `${member.user_id.slice(0, 8)}…${member.user_id.slice(-4)}`;

  return <>
    <PageHeader eyebrow="ACCESO DEL EQUIPO" title="Miembros" description="Personas y niveles de acceso de esta organización." actions={<span className="subtle-count">{members.length} {members.length === 1 ? "miembro" : "miembros"}</span>} />
    <section className="surface member-surface">
      <div className="surface-heading"><div><strong>Miembros de la organización</strong><span>Los roles determinan qué puede consultar y modificar cada persona.</span></div><Users size={18} className="heading-icon" /></div>
      {loading ? <div className="panel-state"><span className="spinner" />Cargando miembros…</div>
        : members.length === 0 ? <div className="empty-state"><div className="empty-symbol"><Users size={19} /></div><h3>No hay miembros</h3><p>Las personas que se unan a esta organización aparecerán aquí.</p></div>
          : <div className="member-list"><div className="member-table-head"><span>MIEMBRO</span><span>ROL</span><span>SE UNIÓ</span><span /></div>
            {members.map((member) => <div className="member-row" key={member.user_id}>
              <span className="member-identity"><span className="account-avatar">{nameFor(member)[0]?.toUpperCase()}</span><span><strong>{nameFor(member)}</strong><small>{member.email ? "Organization member" : `User ID ${member.user_id}`}</small></span></span>
              <span className={`role-chip role-${member.role}`}>{roleLabel(member.role)}</span>
              <time>{new Date(member.created_at).toLocaleDateString()}</time>
              <span className="member-actions">{canManage(member) && <>
                <label className="sr-only" htmlFor={`role-${member.user_id}`}>Rol de {nameFor(member)}</label>
                <select id={`role-${member.user_id}`} className="role-select" value={member.role} onChange={(event) => { if (isRole(event.target.value)) void changeRole(member, event.target.value); }} aria-label={`Cambiar rol de ${nameFor(member)}`}>
                  {(actorRole === "owner" ? ["owner", "admin", "agent", "viewer"] : ["agent", "viewer"]).map((item) => <option value={item} key={item}>{roleLabel(item)}</option>)}
                </select>
                <button className="remove-member" onClick={() => { void removeMember(member); }} aria-label={`Quitar a ${nameFor(member)}`}><X size={15} /></button>
              </>}</span>
            </div>)}</div>}
    </section>
    <section className="surface invitation-surface">
      <div className="surface-heading"><div><strong>Invitar a una persona</strong><span>Concede a un compañero acceso a este espacio.</span></div><UserPlus size={18} className="heading-icon" /></div>
      {canInvite ? <form className="invite-form" onSubmit={invite}>
        <label>Correo electrónico<input type="email" autoComplete="email" value={email} onChange={(event) => setEmail(event.target.value)} placeholder="compañero@empresa.com" required /></label>
        <label>Rol<select value={role} onChange={(event) => { if (isInvitationRole(event.target.value)) setRole(event.target.value); }}><option value="agent">Agente</option><option value="viewer">Solo lectura</option>{actorRole === "owner" && <option value="admin">Administrador</option>}</select></label>
        <button className="button button-dark button-small" disabled={busy}>{busy ? "Preparando…" : "Crear enlace"} <ArrowRight size={14} /></button>
        {inviteUrl && <div className="invite-link-box"><div><Check size={16} /><span><strong>Enlace de invitación listo</strong><small>Caduca en 7 días y solo puede usarlo la persona invitada.</small></span></div><input readOnly value={inviteUrl} aria-label="Enlace de invitación" /><div className="invite-link-actions"><button className="button button-light button-small" type="button" onClick={() => { void copyInvitation(); }}>Copiar enlace</button><a className="button button-light button-small" href={`mailto:${encodeURIComponent(inviteEmail)}?subject=${encodeURIComponent("Invitación a OmniSupport")}&body=${encodeURIComponent(`Te han invitado a unirte a esta organización de OmniSupport. Inicia sesión con ${inviteEmail} y acepta la invitación aquí: ${inviteUrl}`)}`}><Mail size={14} /> Preparar correo</a></div></div>}
      </form> : <div className="permission-note"><Shield size={16} /><span><strong>Gestión de miembros restringida</strong>Solo los propietarios y administradores pueden invitar a otras personas.</span></div>}
      <div className="quiet-note"><Shield size={14} /> Los enlaces son de un solo uso, caducan en siete días y requieren iniciar sesión con el correo invitado.</div>
    </section>
  </>;
}

export function SettingsPage() {
  const { token, organizationId, organization, setOrganization, setError, setNotice } = useWorkspace();
  const { session } = useAuth();
  const [name, setName] = useState(organization?.name ?? "");
  const [busy, setBusy] = useState(false);
  const isOwner = organization?.role === "owner";

  useEffect(() => setName(organization?.name ?? ""), [organization?.name]);

  async function saveOrganization(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!organization) return;
    setBusy(true);
    setError("");
    try {
      await api<void>(`/api/organizations/${organizationId}`, token, {
        method: "PATCH", body: JSON.stringify({ name: name.trim() })
      });
      setOrganization({ ...organization, name: name.trim() });
      setNotice("Organization settings saved.");
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  const fullName = session?.user.user_metadata.full_name || "Not provided";
  return <>
    <PageHeader eyebrow="PREFERENCIAS DEL ESPACIO" title="Configuración" description="Datos de la organización y de tu cuenta." />
    <div className="settings-layout">
      <section className="surface settings-section"><div className="surface-heading"><div><strong>Organización</strong><span>Información de este espacio de soporte.</span></div><Settings size={18} className="heading-icon" /></div>
        {isOwner ? <form className="settings-form" onSubmit={saveOrganization}><label>Nombre de la organización<input value={name} onChange={(event) => setName(event.target.value)} maxLength={160} required /></label><label>ID de la organización<input readOnly value={organizationId} /></label><div className="settings-actions"><span>Solo los propietarios pueden cambiar estos datos.</span><button className="button button-dark button-small" disabled={busy || name.trim() === organization?.name}>{busy ? "Guardando…" : "Guardar cambios"}</button></div></form>
          : <div className="settings-readonly"><span><strong>Nombre</strong>{organization?.name}</span><span><strong>ID de la organización</strong>{organizationId}</span><span><strong>Tu rol</strong>{roleLabel(organization?.role)}</span><p><Shield size={14} /> Solo el propietario puede cambiar estos datos.</p></div>}
      </section>
      <section className="surface settings-section"><div className="surface-heading"><div><strong>Tu perfil</strong><span>Los datos de cuenta los administra Supabase Auth.</span></div><Shield size={18} className="heading-icon" /></div>
        <div className="settings-readonly"><span><strong>Nombre</strong>{fullName}</span><span><strong>Correo electrónico</strong>{session?.user.email}</span><span><strong>Cuenta creada</strong>{session?.user.created_at ? new Date(session.user.created_at).toLocaleDateString() : "—"}</span></div>
        <div className="quiet-note"><Shield size={14} /> Supabase protege tu contraseña y gestiona la autenticación.</div>
      </section>
    </div>
  </>;
}

export function InviteAcceptancePage() {
  const [searchParams] = useSearchParams();
  const useWorkspaceValue = useWorkspace();
  const { token, setError, setNotice, refreshOrganizations } = useWorkspaceValue;
  const navigate = useNavigate();
  const invitationToken = searchParams.get("token");
  const [busy, setBusy] = useState(false);

  async function accept() {
    if (!invitationToken) {
      setError("Falta el token en este enlace de invitación.");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const accepted = await api<{ organizationId: string }>("/api/invitations/accept", token, {
        method: "POST", body: JSON.stringify({ token: invitationToken })
      });
      await refreshOrganizations();
      const joined = await api<Organization>(`/api/organizations/${accepted.organizationId}`, token);
      useWorkspaceValue.setOrganizationId(accepted.organizationId);
      useWorkspaceValue.setOrganization(joined);
      setNotice("Se aceptó la invitación. Te damos la bienvenida a la organización.");
      navigate("/app", { replace: true });
    } catch (cause) {
      setError(errorText(cause));
    } finally {
      setBusy(false);
    }
  }

  return <section className="invite-accept-page">
    <span className="empty-symbol"><UserPlus size={19} /></span><span className="eyebrow">INVITACIÓN A LA ORGANIZACIÓN</span><h1>Te han invitado</h1>
    <p>Acepta la invitación con una sesión iniciada con el correo electrónico al que se envió.</p>
    <div className="invite-accept-actions"><button className="button button-dark" onClick={() => { void accept(); }} disabled={busy || !invitationToken}>{busy ? "Aceptando…" : "Aceptar invitación"} <ArrowRight size={15} /></button><Link className="button button-light" to="/app"><ArrowLeft size={15} /> Volver al espacio</Link></div>
  </section>;
}

export { DashboardLayout };
