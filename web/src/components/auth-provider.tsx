"use client";

import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { usePathname, useRouter } from "next/navigation";
import { authenticate, getAccessToken, hydrateSession, logoutRequest, setAccessToken } from "@/lib/api";
import type { User } from "@/lib/types";

interface AuthContextValue {
  user: User | null;
  isLoading: boolean;
  login: (email: string, password: string) => Promise<void>;
  register: (email: string, displayName: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const router = useRouter();
  const pathname = usePathname();
  const [user, setUser] = useState<User | null>(null);
  const [isLoading, setIsLoading] = useState(true);

  useEffect(() => {
    let active = true;
    void hydrateSession().then((session) => {
      if (active) setUser(session?.user ?? null);
    }).finally(() => {
      if (active) setIsLoading(false);
    });
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    const onExpired = () => {
      setUser(null);
      if (!pathname.startsWith("/login") && !pathname.startsWith("/register")) router.replace("/login");
    };
    window.addEventListener("margin:auth-expired", onExpired);
    return () => window.removeEventListener("margin:auth-expired", onExpired);
  }, [pathname, router]);

  const login = useCallback(async (email: string, password: string) => {
    const session = await authenticate("/api/v1/auth/login", { email, password });
    setUser(session.user);
  }, []);

  const register = useCallback(async (email: string, displayName: string, password: string) => {
    const session = await authenticate("/api/v1/auth/register", { email, displayName, password });
    setUser(session.user);
  }, []);

  const logout = useCallback(async () => {
    try {
      await logoutRequest();
    } finally {
      setAccessToken(null);
      setUser(null);
    }
  }, []);

  const value = useMemo(() => ({ user, isLoading, login, register, logout }), [user, isLoading, login, register, logout]);
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const context = useContext(AuthContext);
  if (!context) throw new Error("useAuth must be used within AuthProvider");
  return context;
}

export function hasSessionToken(): boolean {
  return Boolean(getAccessToken());
}
