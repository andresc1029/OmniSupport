import { useEffect, useState, type FormEvent } from "react";
import type { Session } from "@supabase/supabase-js";
import { api } from "./lib/api";
import { supabase } from "./lib/supabase";

type Organization = { id: string; name: string };
type Conversation = {
  id: string;
  channel: string;
  external_id: string;
  contact_name: string;
  status: string;
  updated_at: string;
};
type Message = { id: string; role: string; content: string; created_at: string };
type SearchResult = { id: string; title: string; excerpt: string };

function errorMessage(cause: unknown): string {
  return cause instanceof Error ? cause.message : "Ocurrió un error inesperado.";
}

export default function App() {
  const [session, setSession] = useState<Session | null>(null);
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [organizations, setOrganizations] = useState<Organization[]>([]);
  const [organizationId, setOrganizationId] = useState("");
  const [organizationName, setOrganizationName] = useState("");
  const [conversations, setConversations] = useState<Conversation[]>([]);
  const [selectedConversation, setSelectedConversation] = useState("");
  const [messages, setMessages] = useState<Message[]>([]);
  const [reply, setReply] = useState("");
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<SearchResult[]>([]);
  const [documentTitle, setDocumentTitle] = useState("");
  const [documentContent, setDocumentContent] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  const token = session?.access_token ?? "";

  useEffect(() => {
    if (!supabase) return;
    supabase.auth.getSession().then(({ data }) => setSession(data.session));
    const { data: { subscription } } = supabase.auth.onAuthStateChange((_event, nextSession) => {
      setSession(nextSession);
      setError("");
    });
    return () => subscription.unsubscribe();
  }, []);

  useEffect(() => {
    if (!token) {
      setOrganizations([]);
      setOrganizationId("");
      return;
    }
    api<Organization[]>("/api/organizations", token)
      .then((items) => {
        setOrganizations(items);
        setOrganizationId((current) => items.some((item) => item.id === current) ? current : items[0]?.id ?? "");
      })
      .catch((cause: Error) => setError(cause.message));
  }, [token]);

  useEffect(() => {
    if (!organizationId || !token) {
      setConversations([]);
      return;
    }
    api<Conversation[]>(`/api/organizations/${organizationId}/conversations`, token)
      .then(setConversations)
      .catch((cause: Error) => setError(cause.message));
  }, [organizationId, token]);

  useEffect(() => {
    if (!organizationId || !selectedConversation || !token) {
      setMessages([]);
      return;
    }
    api<Message[]>(
      `/api/organizations/${organizationId}/conversations/${selectedConversation}/messages`,
      token
    ).then(setMessages).catch((cause: Error) => setError(cause.message));
  }, [organizationId, selectedConversation, token]);

  async function submitLogin(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!supabase) return;
    setBusy(true);
    setError("");
    try {
      const { error: authError } = await supabase.auth.signInWithPassword({ email, password });
      if (authError) setError(authError.message);
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function createOrganization(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setBusy(true);
    setError("");
    try {
      const created = await api<Organization>("/api/organizations", token, {
        method: "POST",
        body: JSON.stringify({ name: organizationName })
      });
      setOrganizations((items) => [...items, created]);
      setOrganizationId(created.id);
      setOrganizationName("");
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function searchKnowledge(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!query.trim() || !organizationId) return;
    setBusy(true);
    setError("");
    try {
      const found = await api<SearchResult[]>(
        `/api/organizations/${organizationId}/knowledge/search?q=${encodeURIComponent(query)}`,
        token
      );
      setResults(found);
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function addDocument(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!organizationId) return;
    setBusy(true);
    setError("");
    try {
      await api("/api/organizations/" + organizationId + "/knowledge", token, {
        method: "POST",
        body: JSON.stringify({ title: documentTitle, content: documentContent })
      });
      setDocumentTitle("");
      setDocumentContent("");
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function sendReply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!organizationId || !selectedConversation || !reply.trim()) return;
    setBusy(true);
    setError("");
    try {
      await api(`/api/organizations/${organizationId}/conversations/${selectedConversation}/messages`, token, {
        method: "POST",
        body: JSON.stringify({ content: reply })
      });
      setReply("");
      const updated = await api<Message[]>(
        `/api/organizations/${organizationId}/conversations/${selectedConversation}/messages`,
        token
      );
      setMessages(updated);
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function toggleHumanControl(conversation: Conversation) {
    if (!organizationId) return;
    setBusy(true);
    setError("");
    try {
      await api<void>(
        `/api/organizations/${organizationId}/conversations/${conversation.id}/status`,
        token,
        { method: "PATCH", body: JSON.stringify({ status: conversation.status === "pending" ? "open" : "pending" }) }
      );
      const updated = await api<Conversation[]>(`/api/organizations/${organizationId}/conversations`, token);
      setConversations(updated);
    } catch (cause) {
      setError(errorMessage(cause));
    } finally {
      setBusy(false);
    }
  }

  async function signOut() {
    if (!supabase) return;
    try {
      const { error: signOutError } = await supabase.auth.signOut();
      if (signOutError) setError(signOutError.message);
    } catch (cause) {
      setError(errorMessage(cause));
    }
  }

  if (!supabase) {
    return <main className="setup-card">
      <span className="eyebrow">OMNISUPPORT AI</span>
      <h1>Configura el dashboard</h1>
      <p>Define VITE_SUPABASE_URL y VITE_SUPABASE_ANON_KEY en frontend-react/.env.local para habilitar el inicio de sesión.</p>
    </main>;
  }

  if (!session) {
    return <main className="login-shell">
      <section className="login-card">
        <span className="eyebrow">OMNISUPPORT AI</span>
        <h1>Soporte claro.<br /><span>Respuestas más rápidas.</span></h1>
        <p>Inicia sesión con tu cuenta de Supabase para gestionar tus conversaciones y conocimiento.</p>
        <form onSubmit={submitLogin} className="stack">
          <label>Correo electrónico<input type="email" autoComplete="email" value={email} onChange={(event) => setEmail(event.target.value)} required /></label>
          <label>Contraseña<input type="password" autoComplete="current-password" value={password} onChange={(event) => setPassword(event.target.value)} required /></label>
          <button disabled={busy}>{busy ? "Ingresando..." : "Iniciar sesión"}</button>
        </form>
        {error && <p className="error">{error}</p>}
      </section>
    </main>;
  }

  return <div className="app-shell">
    <aside className="sidebar">
      <div className="brand"><span className="brand-mark">O</span><span>OmniSupport<small>AI workspace</small></span></div>
      <div className="workspace-label">ESPACIO DE TRABAJO</div>
      {organizations.length > 0 && <select aria-label="Organización" value={organizationId} onChange={(event) => setOrganizationId(event.target.value)}>
        {organizations.map((organization) => <option key={organization.id} value={organization.id}>{organization.name}</option>)}
      </select>}
      <div className="side-nav"><span className="active">◉ <span>Conversaciones</span></span><span>⌕ <span>Base de conocimiento</span></span></div>
      <div className="sidebar-footer">
        <span className="avatar">{session.user.email?.[0]?.toUpperCase() ?? "U"}</span>
        <span className="user-email">{session.user.email}</span>
        <button className="signout" onClick={() => { void signOut(); }} aria-label="Cerrar sesión">↗</button>
      </div>
    </aside>
    <main className="main-content">
      <header className="topbar"><div><span className="eyebrow">CENTRO DE SOPORTE</span><h1>Conversaciones</h1></div><span className="connection"><i /> Servicios conectados</span></header>
      {error && <div className="notice error">{error}</div>}
      {!organizationId ? <section className="panel create-org">
        <h2>Crea tu espacio de trabajo</h2>
        <p>Las conversaciones y documentos se mantendrán aislados por organización.</p>
        <form className="inline-form" onSubmit={createOrganization}>
          <input value={organizationName} onChange={(event) => setOrganizationName(event.target.value)} placeholder="Nombre de la empresa" required />
          <button disabled={busy}>Crear organización</button>
        </form>
      </section> : <div className="dashboard-grid">
        <section className="panel conversation-panel">
          <div className="panel-heading"><div><h2>Bandeja de entrada</h2><p>{conversations.length} conversaciones</p></div><span className="pill">En vivo</span></div>
          {conversations.length === 0 ? <div className="empty-state"><div className="empty-icon">✳</div><h3>Aún no hay conversaciones</h3><p>Los nuevos mensajes aparecerán aquí cuando llegue el primer webhook.</p></div> :
            <div className="conversation-list">{conversations.map((conversation) =>
              <button className={`conversation-row ${selectedConversation === conversation.id ? "selected" : ""}`} key={conversation.id} onClick={() => setSelectedConversation(conversation.id)}>
                <span className="contact-avatar">{conversation.contact_name?.[0]?.toUpperCase() || "C"}</span>
                <span className="conversation-summary"><strong>{conversation.contact_name || conversation.external_id}</strong><small>{conversation.channel} · {conversation.status}</small></span>
                <time>{new Date(conversation.updated_at).toLocaleDateString()}</time>
              </button>)}</div>}
        </section>
        <section className="panel message-panel">
          <div className="panel-heading"><div><h2>{selectedConversation ? "Detalle de conversación" : "Actividad reciente"}</h2><p>{selectedConversation ? "Historial de mensajes" : "Selecciona una conversación para ver sus mensajes"}</p></div>
            {selectedConversation && <button className="control-button" disabled={busy} onClick={() => {
              const conversation = conversations.find((item) => item.id === selectedConversation);
              if (conversation) void toggleHumanControl(conversation);
            }}>{conversations.find((item) => item.id === selectedConversation)?.status === "pending" ? "Reactivar IA" : "Tomar conversación"}</button>}
          </div>
          {selectedConversation && <div className="messages">{messages.map((message) =>
            <article className={`message ${message.role}`} key={message.id}><span>{message.role === "customer" ? "Cliente" : message.role === "assistant" ? "Asistente IA" : "Agente"}</span><p>{message.content}</p></article>)}</div>}
          {selectedConversation && <form className="reply-form" onSubmit={sendReply}>
            <input value={reply} onChange={(event) => setReply(event.target.value)} placeholder="Escribe una respuesta para el cliente..." required />
            <button disabled={busy}>Enviar</button>
          </form>}
        </section>
        <section className="panel knowledge-panel">
          <div className="panel-heading"><div><h2>Conocimiento</h2><p>Búsqueda textual para respuestas con contexto</p></div><span className="knowledge-icon">⌕</span></div>
          <form className="inline-form" onSubmit={searchKnowledge}>
            <input value={query} onChange={(event) => setQuery(event.target.value)} placeholder="Buscar en tus documentos..." required />
            <button disabled={busy}>Buscar</button>
          </form>
          {results.map((result) => <article className="search-result" key={result.id}><strong>{result.title}</strong><p>{result.excerpt}</p></article>)}
          <details className="add-document">
            <summary>Añadir documento de texto</summary>
            <form className="stack" onSubmit={addDocument}>
              <input value={documentTitle} onChange={(event) => setDocumentTitle(event.target.value)} placeholder="Título" required />
              <textarea value={documentContent} onChange={(event) => setDocumentContent(event.target.value)} placeholder="Pega aquí el texto de tu documento" rows={4} required />
              <button disabled={busy}>Guardar documento</button>
            </form>
          </details>
        </section>
      </div>}
    </main>
  </div>;
}
