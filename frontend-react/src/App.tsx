import { AlertCircle, X } from "lucide-react";
import { BrowserRouter, Navigate, Route, Routes } from "react-router-dom";
import { ProtectedRoute } from "./components/ProtectedRoute";
import { useAuth } from "./contexts/AuthContext";
import {
  ForgotPasswordPage, LandingPage, LoginPage, RegisterPage, ResetPasswordPage
} from "./pages/AuthPages";
import {
  DashboardLayout, InboxPage, InviteAcceptancePage, KnowledgePage, MembersPage, SettingsPage
} from "./pages/Dashboard";

function AuthErrorBanner() {
  const { authError, clearAuthError } = useAuth();
  if (!authError) return null;
  return <div className="auth-error-banner" role="alert"><AlertCircle size={15} />{authError}
    <button className="notice-close" onClick={clearAuthError} aria-label="Cerrar error"><X size={15} /></button>
  </div>;
}

export default function App() {
  return <BrowserRouter>
    <AuthErrorBanner />
    <Routes>
      <Route path="/" element={<LandingPage />} />
      <Route path="/login" element={<LoginPage />} />
      <Route path="/register" element={<RegisterPage />} />
      <Route path="/forgot-password" element={<ForgotPasswordPage />} />
      <Route path="/reset-password" element={<ResetPasswordPage />} />
      <Route element={<ProtectedRoute />}>
        <Route path="/invite" element={<DashboardLayout />}>
          <Route index element={<InviteAcceptancePage />} />
        </Route>
        <Route path="/app" element={<DashboardLayout />}>
          <Route index element={<Navigate to="inbox" replace />} />
          <Route path="inbox" element={<InboxPage />} />
          <Route path="knowledge" element={<KnowledgePage />} />
          <Route path="members" element={<MembersPage />} />
          <Route path="settings" element={<SettingsPage />} />
        </Route>
      </Route>
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  </BrowserRouter>;
}
