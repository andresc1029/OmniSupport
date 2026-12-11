import { useState, type FormEvent, type ReactNode } from "react";
import { ArrowRight, Check, LockKeyhole, Mail, MessageSquareText, ShieldCheck } from "lucide-react";
import { Link, Navigate, useLocation, useNavigate } from "react-router-dom";
import { useAuth } from "../contexts/AuthContext";
import { supabase } from "../lib/supabase";

function messageFrom(error: unknown) {
  return error instanceof Error ? error.message : "Ocurrió un error inesperado. Inténtalo de nuevo.";
}

function AuthLayout({ children, aside = true }: { children: ReactNode; aside?: boolean }) {
  return <main className={`auth-layout ${aside ? "" : "auth-layout-centered"}`}>
    <section className="auth-form-side">
      <Link to="/" className="brand auth-brand"><span className="brand-mark">O</span><span>OmniSupport<small>AI workspace</small></span></Link>
      <div className="auth-form-content">{children}</div>
      <p className="auth-legal">Espacio seguro para equipos de atención al cliente.</p>
    </section>
    {aside && <aside className="auth-story">
      <div className="story-content">
        <span className="story-kicker"><span /> ATENCIÓN AL CLIENTE, CON OTRO ENFOQUE</span>
        <h2>Cada conversación,<br />con más <em>claridad.</em></h2>
        <p>Reúne la bandeja de soporte y el conocimiento de tu empresa en un espacio de trabajo.</p>
        <div className="story-proof"><span><ShieldCheck size={16} /> Privacidad por organización</span><span><MessageSquareText size={16} /> Atención humana, con ayuda de IA</span></div>
      </div>
      <span className="story-caption">OMNISUPPORT AI · WORKSPACE</span>
    </aside>}
  </main>;
}

function SetupMessage() {
  return <div className="inline-notice error-notice">
    Añade la URL pública y la clave publicable de Supabase a <code>frontend-react/.env.local</code> para habilitar la autenticación.
  </div>;
}

export function LandingPage() {
  const { session } = useAuth();
  if (session) return <Navigate to="/app" replace />;
  return <main className="landing">
    <nav className="landing-nav">
      <Link to="/" className="brand"><span className="brand-mark">O</span><span>OmniSupport<small>AI workspace</small></span></Link>
      <div><Link className="nav-login" to="/login">Iniciar sesión</Link><Link className="button button-dark" to="/register">Comenzar <ArrowRight size={15} /></Link></div>
    </nav>
    <section className="landing-hero">
      <span className="eyebrow"><span className="eyebrow-rule" /> ATENCIÓN AL CLIENTE, EN SINTONÍA</span>
      <h1>Una atención más<br /><em>humana.</em></h1>
      <p>Un espacio para conversar con tus clientes, consultar el conocimiento de tu empresa y colaborar en equipo.</p>
      <div className="landing-actions"><Link className="button button-dark" to="/register">Crear espacio de trabajo <ArrowRight size={16} /></Link><Link className="text-link" to="/login">¿Ya tienes una cuenta? Inicia sesión</Link></div>
      <div className="landing-principles"><span><Check size={15} /> Tu equipo, en un solo lugar</span><span><Check size={15} /> Respuestas basadas en conocimiento</span><span><Check size={15} /> Acceso por organización</span></div>
    </section>
    <section className="landing-preview" aria-label="Vista previa de la plataforma">
      <div className="preview-top"><span className="preview-dots"><i /><i /><i /></span><span>OMNISUPPORT / BANDEJA</span><span className="preview-status"><i /> Espacio listo</span></div>
      <div className="preview-body">
        <div className="preview-side"><div className="preview-logo">O</div><span className="preview-side-active"><MessageSquareText size={16} /></span><span><LockKeyhole size={15} /></span></div>
        <div className="preview-inbox"><div className="preview-title">Conversaciones <span>—</span></div><div className="preview-empty"><div><Mail size={18} /></div><strong>Tu bandeja empieza aquí</strong><span>Las conversaciones aparecerán cuando conectes tus canales de soporte.</span></div></div>
        <div className="preview-detail"><span className="preview-detail-line" /><span className="preview-detail-line short" /><div className="preview-detail-empty">Una buena respuesta empieza con contexto.</div></div>
      </div>
    </section>
    <footer className="landing-footer"><span>OMNISUPPORT AI</span><span>Atención cercana, creada para equipos.</span></footer>
  </main>;
}

export function LoginPage() {
  const { session } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  if (session) return <Navigate to="/app" replace />;

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!supabase) return;
    setBusy(true);
    setError("");
    try {
      const { error: authError } = await supabase.auth.signInWithPassword({ email: email.trim(), password });
      if (authError) throw authError;
      const from = (location.state as { from?: { pathname?: string; search?: string; hash?: string } } | null)?.from;
      navigate(from?.pathname ? `${from.pathname}${from.search ?? ""}${from.hash ?? ""}` : "/app", { replace: true });
    } catch (cause) {
      setError(messageFrom(cause));
    } finally {
      setBusy(false);
    }
  }

  return <AuthLayout><span className="eyebrow">TE DAMOS LA BIENVENIDA</span><h1>Inicia sesión en tu espacio</h1><p className="auth-intro">Continúa donde lo dejó tu equipo.</p>
    {!supabase ? <SetupMessage /> : <>
      <form className="auth-form" onSubmit={submit}>
        <label>Correo electrónico<input type="email" autoComplete="email" value={email} onChange={(event) => setEmail(event.target.value)} required /></label>
        <label>Contraseña<input type="password" autoComplete="current-password" value={password} onChange={(event) => setPassword(event.target.value)} required /></label>
        {error && <div className="inline-notice error-notice" role="alert">{error}</div>}
        <button className="button button-dark button-wide" disabled={busy}>{busy ? "Iniciando sesión…" : "Iniciar sesión"} <ArrowRight size={16} /></button>
      </form>
      <Link className="forgot-link" to="/forgot-password">¿Olvidaste tu contraseña?</Link>
    </>}
    <p className="auth-switch">¿Aún no tienes cuenta? <Link to="/register" state={location.state}>Regístrate</Link></p>
  </AuthLayout>;
}

export function RegisterPage() {
  const { session } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const [name, setName] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [success, setSuccess] = useState("");

  if (session) return <Navigate to="/app" replace />;

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!supabase) return;
    setError("");
    setSuccess("");
    if (password.length < 8) {
      setError("La contraseña debe tener al menos 8 caracteres.");
      return;
    }
    if (password !== confirmation) {
      setError("Las contraseñas no coinciden.");
      return;
    }
    setBusy(true);
    try {
      const from = (location.state as { from?: { pathname?: string; search?: string; hash?: string } } | null)?.from;
      const returnPath = from?.pathname ? `${from.pathname}${from.search ?? ""}${from.hash ?? ""}` : null;
      const { data, error: authError } = await supabase.auth.signUp({
        email: email.trim(),
        password,
        options: {
          data: { full_name: name.trim() },
          ...(returnPath ? { emailRedirectTo: `${window.location.origin}${returnPath}` } : {})
        }
      });
      if (authError) throw authError;
      if (data.session) {
        setSuccess("Tu cuenta está lista. Abriendo el espacio de trabajo…");
        navigate(returnPath ?? "/app", { replace: true });
      } else {
        setSuccess("Cuenta creada. Revisa tu correo para confirmar la dirección y luego inicia sesión.");
      }
    } catch (cause) {
      setError(messageFrom(cause));
    } finally {
      setBusy(false);
    }
  }

  return <AuthLayout><span className="eyebrow">CREA TU ESPACIO DE TRABAJO</span><h1>Crea tu cuenta</h1><p className="auth-intro">Configura tu perfil y reúne a tu equipo.</p>
    {!supabase ? <SetupMessage /> : <form className="auth-form" onSubmit={submit}>
      <label>Nombre completo<input autoComplete="name" value={name} onChange={(event) => setName(event.target.value)} required maxLength={120} /></label>
      <label>Correo electrónico<input type="email" autoComplete="email" value={email} onChange={(event) => setEmail(event.target.value)} required /></label>
      <label>Contraseña<input type="password" autoComplete="new-password" value={password} onChange={(event) => setPassword(event.target.value)} required minLength={8} /></label>
      <label>Confirmar contraseña<input type="password" autoComplete="new-password" value={confirmation} onChange={(event) => setConfirmation(event.target.value)} required minLength={8} /></label>
      {error && <div className="inline-notice error-notice" role="alert">{error}</div>}
      {success && <div className="inline-notice success-notice" role="status">{success}</div>}
      <button className="button button-dark button-wide" disabled={busy}>{busy ? "Creando cuenta…" : "Crear cuenta"} <ArrowRight size={16} /></button>
    </form>}
    <p className="auth-switch">¿Ya tienes una cuenta? <Link to="/login" state={location.state}>Inicia sesión</Link></p>
  </AuthLayout>;
}

export function ResetPasswordPage() {
  const { session } = useAuth();
  const [password, setPassword] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [success, setSuccess] = useState(false);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!supabase) return;
    if (password.length < 8) {
      setError("La contraseña debe tener al menos 8 caracteres.");
      return;
    }
    if (password !== confirmation) {
      setError("Las contraseñas no coinciden.");
      return;
    }
    setBusy(true);
    setError("");
    try {
      const { error: updateError } = await supabase.auth.updateUser({ password });
      if (updateError) throw updateError;
      setSuccess(true);
    } catch (cause) {
      setError(messageFrom(cause));
    } finally {
      setBusy(false);
    }
  }

  return <AuthLayout aside={false}><span className="eyebrow">RECUPERACIÓN DE CUENTA</span><h1>Elige una contraseña nueva</h1><p className="auth-intro">Configura una nueva contraseña para tu cuenta de OmniSupport.</p>
    {!supabase ? <SetupMessage /> : success ? <div className="inline-notice success-notice" role="status">Tu contraseña se actualizó. <Link to="/app">Ir al espacio de trabajo</Link></div>
      : !session ? <div className="inline-notice error-notice">El enlace ya no es válido. <Link to="/forgot-password">Solicita otro enlace</Link>.</div>
        : <form className="auth-form" onSubmit={(event) => { void submit(event); }}>
          <label>Nueva contraseña<input type="password" autoComplete="new-password" value={password} onChange={(event) => setPassword(event.target.value)} minLength={8} required /></label>
          <label>Confirmar contraseña<input type="password" autoComplete="new-password" value={confirmation} onChange={(event) => setConfirmation(event.target.value)} minLength={8} required /></label>
          {error && <div className="inline-notice error-notice" role="alert">{error}</div>}
          <button className="button button-dark button-wide" disabled={busy}>{busy ? "Actualizando…" : "Actualizar contraseña"} <ArrowRight size={16} /></button>
        </form>}
    <p className="auth-switch"><Link to="/login">Volver a iniciar sesión</Link></p>
  </AuthLayout>;
}

export function ForgotPasswordPage() {
  const [email, setEmail] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [success, setSuccess] = useState("");

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!supabase) return;
    setBusy(true);
    setError("");
    setSuccess("");
    try {
      const { error: resetError } = await supabase.auth.resetPasswordForEmail(email.trim(), {
        redirectTo: `${window.location.origin}/reset-password`
      });
      if (resetError) throw resetError;
      setSuccess("Si existe una cuenta con esa dirección, recibirás instrucciones para restablecer la contraseña.");
    } catch (cause) {
      setError(messageFrom(cause));
    } finally {
      setBusy(false);
    }
  }

  return <AuthLayout aside={false}><span className="eyebrow">RECUPERACIÓN DE CUENTA</span><h1>Restablece tu contraseña</h1><p className="auth-intro">Te enviaremos un enlace seguro a tu correo electrónico.</p>
    {!supabase ? <SetupMessage /> : <form className="auth-form" onSubmit={submit}>
      <label>Correo electrónico<input type="email" autoComplete="email" value={email} onChange={(event) => setEmail(event.target.value)} required /></label>
      {error && <div className="inline-notice error-notice" role="alert">{error}</div>}
      {success && <div className="inline-notice success-notice" role="status">{success}</div>}
      <button className="button button-dark button-wide" disabled={busy}>{busy ? "Enviando…" : "Enviar enlace"} <ArrowRight size={16} /></button>
    </form>}
    <p className="auth-switch"><Link to="/login">Volver a iniciar sesión</Link></p>
  </AuthLayout>;
}
