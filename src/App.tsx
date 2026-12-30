import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Activity,
  ClipboardList,
  Settings,
  ShieldCheck,
  Users,
  SlidersHorizontal,
  LogOut,
  RefreshCw,
  AlertTriangle,
} from 'lucide-react';
import AuthScreen from './components/AuthScreen';
import LiveTransactionsTab from './components/LiveTransactionsTab';
import SalespeopleTab from './components/SalespeopleTab';
import RulesAndSimulatorTab from './components/RulesAndSimulatorTab';
import SetupTab from './components/SetupTab';
import AccountTab from './components/AccountTab';
import { writeLocalSalespeople } from './lib/localDeviceDb';
import type {
  AppSettingsPublic,
  AuthResponse,
  DashboardSummary,
  Salesperson,
  SheetSyncStatus,
  SimulateSmsResponse,
  TransactionLog,
  TransactionsResponse,
  UserProfile,
} from './types';

type TabId = 'transactions' | 'salespeople' | 'rules' | 'setup' | 'account';

const TOKEN_KEY = 'paymentcheck_web_session';
const emptySettings: AppSettingsPublic = {
  bankWhitelist: [],
  hideAccountBalance: true,
  ignoreDebitsAndOtps: true,
  webhookApiKey: '',
  hasBotToken: false,
  botTokenMasked: '',
  botUsername: null,
  botTokenLockedByEnv: false,
};
const emptySummary: DashboardSummary = {
  totalVerifiedToday: 0,
  verifiedCountToday: 0,
  totalCount: 0,
  sentCount: 0,
  ignoredCount: 0,
  failedCount: 0,
  todaySentCount: 0,
  todayFailedCount: 0,
  deliverySuccessRate: null,
  lastDeliveryAt: null,
  lastFailureAt: null,
  lastFailureReason: null,
  activeSalesperson: null,
  activeSalespeople: [],
};

async function api<T>(path: string, token: string | null, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers);
  if (init.body && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
  if (token) headers.set('Authorization', `Bearer ${token}`);
  const response = await fetch(path, { ...init, headers });
  const contentType = response.headers.get('content-type') || '';
  const body = contentType.includes('application/json')
    ? await response.json()
    : await response.text();
  if (!response.ok) {
    const message =
      body && typeof body === 'object' && 'error' in body
        ? String((body as { error: unknown }).error)
        : `Request failed (${response.status})`;
    throw new Error(message);
  }
  return body as T;
}

function syncStatus(value: unknown): SheetSyncStatus {
  if (!value || typeof value !== 'object') return { synced: false };
  const status = value as { synced?: unknown; message?: unknown };
  return {
    synced: Boolean(status.synced),
    message: typeof status.message === 'string' ? status.message : undefined,
  };
}

const tabs: Array<{ id: TabId; label: string; icon: typeof Activity }> = [
  { id: 'transactions', label: 'Transactions', icon: Activity },
  { id: 'salespeople', label: 'Salespeople', icon: Users },
  { id: 'rules', label: 'Banks & Rules', icon: SlidersHorizontal },
  { id: 'setup', label: 'Connection & Setup', icon: Settings },
  { id: 'account', label: 'Account', icon: ShieldCheck },
];

export default function App() {
  const [token, setToken] = useState<string | null>(() => {
    try { return window.sessionStorage.getItem(TOKEN_KEY); } catch { return null; }
  });
  const [user, setUser] = useState<UserProfile | null>(null);
  const [persistentEncryptionKey, setPersistentEncryptionKey] = useState(false);
  const [settings, setSettings] = useState<AppSettingsPublic>(emptySettings);
  const [salespeople, setSalespeople] = useState<Salesperson[]>([]);
  const [transactions, setTransactions] = useState<TransactionLog[]>([]);
  const [summary, setSummary] = useState<DashboardSummary>(emptySummary);
  const [activeTab, setActiveTab] = useState<TabId>('transactions');
  const [booting, setBooting] = useState(Boolean(token));
  const [loadingTransactions, setLoadingTransactions] = useState(false);
  const [transactionError, setTransactionError] = useState<string | null>(null);
  const [lastSheetSync, setLastSheetSync] = useState<SheetSyncStatus | null>(null);
  const [rosterSavedAt, setRosterSavedAt] = useState<string | null>(null);
  const [rosterEngine, setRosterEngine] = useState<'IndexedDB' | 'LocalStorage'>('IndexedDB');
  const [globalError, setGlobalError] = useState<string | null>(null);

  const saveToken = useCallback((next: string | null) => {
    setToken(next);
    try {
      if (next) window.sessionStorage.setItem(TOKEN_KEY, next);
      else window.sessionStorage.removeItem(TOKEN_KEY);
    } catch {
      // Session storage may be disabled; keep the token in memory for this tab.
    }
  }, []);

  const loadTransactions = useCallback(async (authToken: string) => {
    setLoadingTransactions(true);
    setTransactionError(null);
    try {
      const data = await api<TransactionsResponse>('/api/transactions', authToken);
      setTransactions(Array.isArray(data.transactions) ? data.transactions : []);
      setSummary(data.summary || emptySummary);
    } catch (error) {
      setTransactionError(error instanceof Error ? error.message : 'Unable to load transactions.');
    } finally {
      setLoadingTransactions(false);
    }
  }, []);

  const loadWorkspace = useCallback(async (authToken: string) => {
    setBooting(true);
    setGlobalError(null);
    try {
      const [me, settingData, staffData, txData] = await Promise.all([
        api<{ user: UserProfile; persistentEncryptionKey: boolean }>('/api/auth/me', authToken),
        api<{ settings: AppSettingsPublic }>('/api/settings', authToken),
        api<{ salespeople: Salesperson[] }>('/api/salespeople', authToken),
        api<TransactionsResponse>('/api/transactions', authToken),
      ]);
      setUser(me.user);
      setPersistentEncryptionKey(Boolean(me.persistentEncryptionKey));
      setSettings(settingData.settings || emptySettings);
      setSalespeople(staffData.salespeople || []);
      setTransactions(txData.transactions || []);
      setSummary(txData.summary || emptySummary);
      const stored = await writeLocalSalespeople(me.user.id, staffData.salespeople || [], false);
      setRosterSavedAt(stored.savedAt);
      setRosterEngine(stored.engine);
    } catch (error) {
      saveToken(null);
      setUser(null);
      setGlobalError(error instanceof Error ? error.message : 'Unable to load your workspace.');
    } finally {
      setBooting(false);
    }
  }, [saveToken]);

  useEffect(() => {
    if (token) void loadWorkspace(token);
    else setBooting(false);
  }, [token, loadWorkspace]);

  const authenticate = async (path: '/api/auth/login' | '/api/auth/register', payload: Record<string, string>) => {
    const data = await api<AuthResponse>(path, null, { method: 'POST', body: JSON.stringify(payload) });
    saveToken(data.token);
    setUser(data.user);
    setPersistentEncryptionKey(Boolean(data.persistentEncryptionKey));
    setLastSheetSync(syncStatus(data.sheetSync));
    await loadWorkspace(data.token);
  };

  const requireToken = () => {
    if (!token) throw new Error('Your session has expired. Please sign in again.');
    return token;
  };

  const updateSettings = async (patch: Partial<AppSettingsPublic>) => {
    const data = await api<{ settings: AppSettingsPublic; sheetSync?: SheetSyncStatus }>(
      '/api/settings', requireToken(), { method: 'PUT', body: JSON.stringify(patch) }
    );
    setSettings(data.settings);
    if (data.sheetSync) setLastSheetSync(syncStatus(data.sheetSync));
    return data.sheetSync ? syncStatus(data.sheetSync) : undefined;
  };

  const refreshSalespeople = async () => {
    const data = await api<{ salespeople: Salesperson[] }>('/api/salespeople', requireToken());
    setSalespeople(data.salespeople || []);
    if (user) {
      const stored = await writeLocalSalespeople(user.id, data.salespeople || [], false);
      setRosterSavedAt(stored.savedAt);
      setRosterEngine(stored.engine);
    }
  };

  const createSalesperson = async (payload: {
    name: string; phoneNote: string; telegramChatId: string; isOnDuty: boolean;
  }) => {
    const data = await api<{ salesperson: Salesperson; sheetSync: SheetSyncStatus }>(
      '/api/salespeople', requireToken(), { method: 'POST', body: JSON.stringify(payload) }
    );
    setSalespeople((old) => [...old, data.salesperson]);
    setLastSheetSync(syncStatus(data.sheetSync));
    if (user) {
      const stored = await writeLocalSalespeople(user.id, [...salespeople, data.salesperson], false);
      setRosterSavedAt(stored.savedAt); setRosterEngine(stored.engine);
    }
  };

  const updateSalesperson = async (id: string, patch: Partial<Salesperson>) => {
    const data = await api<{ salesperson: Salesperson; sheetSync: SheetSyncStatus }>(
      `/api/salespeople/${encodeURIComponent(id)}`, requireToken(),
      { method: 'PUT', body: JSON.stringify(patch) }
    );
    const next = salespeople.map((person) => person.id === id ? data.salesperson : person);
    setSalespeople(next);
    setLastSheetSync(syncStatus(data.sheetSync));
    if (user) {
      const stored = await writeLocalSalespeople(user.id, next, false);
      setRosterSavedAt(stored.savedAt); setRosterEngine(stored.engine);
    }
  };

  const deleteSalesperson = async (id: string) => {
    const data = await api<{ sheetSync: SheetSyncStatus }>(
      `/api/salespeople/${encodeURIComponent(id)}`, requireToken(), { method: 'DELETE' }
    );
    const next = salespeople.filter((person) => person.id !== id);
    setSalespeople(next);
    setLastSheetSync(syncStatus(data.sheetSync));
    if (user) {
      const stored = await writeLocalSalespeople(user.id, next, false);
      setRosterSavedAt(stored.savedAt); setRosterEngine(stored.engine);
    }
  };

  const toggleSalesperson = async (id: string) => {
    const person = salespeople.find((item) => item.id === id);
    if (!person) return;
    await updateSalesperson(id, { isOnDuty: !person.isOnDuty });
  };

  const setAllOnDuty = async (onDuty: boolean) => {
    await Promise.all(salespeople.map((person) =>
      api(`/api/salespeople/${encodeURIComponent(person.id)}`, requireToken(), {
        method: 'PUT', body: JSON.stringify({ isOnDuty: onDuty }),
      })
    ));
    await refreshSalespeople();
  };

  const syncLocalRoster = async () => {
    const data = await api<{ salespeople: Salesperson[]; sheetSync: SheetSyncStatus }>(
      '/api/salespeople/sync', requireToken(),
      { method: 'PUT', body: JSON.stringify({ salespeople }) }
    );
    setSalespeople(data.salespeople || []);
    setLastSheetSync(syncStatus(data.sheetSync));
    if (user) {
      const stored = await writeLocalSalespeople(user.id, data.salespeople || [], false);
      setRosterSavedAt(stored.savedAt); setRosterEngine(stored.engine);
    }
  };

  const signOut = () => {
    saveToken(null);
    setUser(null);
    setSalespeople([]);
    setTransactions([]);
    setSummary(emptySummary);
    setSettings(emptySettings);
    setActiveTab('transactions');
  };

  const updateProfile = async (payload: {
    email: string; phoneNumber: string; shopName: string;
    currentPassword?: string; newPassword?: string;
  }): Promise<SheetSyncStatus> => {
    const data = await api<{ user: UserProfile; sheetSync: SheetSyncStatus }>(
      '/api/auth/profile', requireToken(), { method: 'PUT', body: JSON.stringify(payload) }
    );
    setUser(data.user);
    const status = syncStatus(data.sheetSync);
    setLastSheetSync(status);
    return status;
  };

  const deleteAccount = async (password: string) => {
    await api('/api/auth/profile', requireToken(), { method: 'DELETE', body: JSON.stringify({ password }) });
    signOut();
  };

  const resendTransaction = async (id: string) => {
    await api(`/api/transactions/${encodeURIComponent(id)}/resend`, requireToken(), { method: 'POST' });
    await loadTransactions(requireToken());
  };

  const simulateSms = async (payload: { sender: string; message: string }): Promise<SimulateSmsResponse> => {
    const result = await api<SimulateSmsResponse>('/api/test-sms', requireToken(), {
      method: 'POST', body: JSON.stringify(payload),
    });
    await loadTransactions(requireToken());
    return result;
  };

  const saveBotToken = async (telegramBotToken: string) => {
    await updateSettings({ telegramBotToken } as Partial<AppSettingsPublic>);
  };

  const testTelegram = async (options: { telegramBotToken?: string; sendTestPing: boolean }) => {
    const result = await api<{
      ok: boolean; username?: string; pingSent?: boolean; pingError?: string; error?: string;
      settings?: AppSettingsPublic;
    }>('/api/settings/test-telegram', requireToken(), {
      method: 'POST', body: JSON.stringify(options),
    });
    if (result.settings) setSettings(result.settings);
    return { ok: result.ok, username: result.username, pingSent: result.pingSent, pingError: result.pingError };
  };

  const fetchAppsScriptCode = async () => {
    const result = await api<{ code: string }>('/api/apps-script-code', requireToken());
    return result.code;
  };

  const downloadAndroidProject = async () => {
    const response = await fetch('/api/android-project.zip');
    if (!response.ok) throw new Error('Unable to download the Android project.');
    const blob = await response.blob();
    const url = window.URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = 'ShopPayVerifier-Android.zip';
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
    window.URL.revokeObjectURL(url);
  };

  const activeTabContent = useMemo(() => {
    if (!user || !token) return null;
    switch (activeTab) {
      case 'transactions':
        return <LiveTransactionsTab
          transactions={transactions} summary={summary} isLoading={loadingTransactions}
          error={transactionError} onRefresh={() => void loadTransactions(token)}
          onResend={resendTransaction} onSwitchToSalespeople={() => setActiveTab('salespeople')}
          onSwitchToSimulator={() => setActiveTab('rules')}
        />;
      case 'salespeople':
        return <SalespeopleTab salespeople={salespeople}
          localStorageMeta={{ savedAt: rosterSavedAt, engine: rosterEngine }}
          onToggleOnDuty={toggleSalesperson} onSetAllOnDuty={setAllOnDuty}
          onCreate={createSalesperson} onUpdate={updateSalesperson}
          onDelete={deleteSalesperson} onSyncLocalToServer={syncLocalRoster} />;
      case 'rules':
        return <RulesAndSimulatorTab settings={settings}
          onUpdateSettings={updateSettings} onSimulateSms={simulateSms} />;
      case 'setup':
        return <SetupTab settings={settings} onSaveBotToken={saveBotToken}
          onTestTelegram={testTelegram}
          onRegenerateKey={async () => {
            const data = await api<{ settings: AppSettingsPublic }>(
              '/api/settings/regenerate-key', requireToken(), { method: 'POST' }
            );
            setSettings(data.settings);
          }}
          onFetchAppsScriptCode={fetchAppsScriptCode}
          onDownloadAndroidProject={downloadAndroidProject} />;
      case 'account':
        return <AccountTab user={user} persistentEncryptionKey={persistentEncryptionKey}
          lastSheetSync={lastSheetSync} onUpdateProfile={updateProfile}
          onDeleteAccount={deleteAccount} onSignOut={signOut} />;
    }
  }, [
    activeTab, user, token, transactions, summary, loadingTransactions, transactionError,
    salespeople, rosterSavedAt, rosterEngine, settings, persistentEncryptionKey, lastSheetSync,
    loadTransactions, resendTransaction, toggleSalesperson, setAllOnDuty, createSalesperson,
    updateSalesperson, deleteSalesperson, syncLocalRoster, updateSettings, simulateSms,
    saveBotToken, testTelegram, fetchAppsScriptCode, downloadAndroidProject, updateProfile,
    deleteAccount,
  ]);

  if (booting) {
    return <main className="min-h-screen grid place-items-center bg-slate-50 text-slate-600">
      <div className="text-center"><RefreshCw className="mx-auto h-7 w-7 animate-spin text-teal-700" />
        <p className="mt-3 text-sm">Loading your secure workspace…</p></div>
    </main>;
  }

  if (!token || !user) {
    return <><AuthScreen
      onLogin={(payload) => authenticate('/api/auth/login', payload)}
      onRegister={(payload) => authenticate('/api/auth/register', payload)}
    />{globalError && <div role="alert" className="fixed bottom-4 left-4 right-4 mx-auto max-w-xl rounded-lg border border-red-200 bg-red-50 p-3 text-sm text-red-800">{globalError}</div>}</>;
  }

  return <div className="min-h-screen bg-slate-50 text-slate-900">
    <header className="sticky top-0 z-20 border-b border-slate-200 bg-white/95 backdrop-blur">
      <div className="mx-auto flex max-w-7xl items-center justify-between gap-4 px-4 py-3 sm:px-6">
        <div className="flex items-center gap-3">
          <div className="grid h-10 w-10 place-items-center rounded-xl bg-teal-700 text-white"><ShieldCheck className="h-5 w-5" /></div>
          <div><p className="font-display text-base font-bold">PaymentCheck</p>
            <p className="text-[11px] text-slate-500">{user.shopName} · Secure workspace</p></div>
        </div>
        <div className="flex items-center gap-2">
          <span className="hidden text-xs text-slate-500 sm:inline">{user.email}</span>
          <button onClick={signOut} className="inline-flex min-h-9 items-center gap-1.5 rounded-lg border border-slate-200 px-3 text-xs font-medium hover:bg-slate-50" type="button">
            <LogOut className="h-3.5 w-3.5" /> Sign out
          </button>
        </div>
      </div>
      <nav className="mx-auto flex max-w-7xl gap-1 overflow-x-auto px-4 sm:px-6" aria-label="Main navigation">
        {tabs.map(({ id, label, icon: Icon }) => <button key={id} type="button"
          onClick={() => setActiveTab(id)} aria-current={activeTab === id ? 'page' : undefined}
          className={`inline-flex min-h-11 shrink-0 items-center gap-2 border-b-2 px-3 text-xs font-medium transition-colors ${activeTab === id ? 'border-teal-700 text-teal-800' : 'border-transparent text-slate-500 hover:text-slate-900'}`}>
          <Icon className="h-4 w-4" />{label}
        </button>)}
      </nav>
    </header>
    <main className="mx-auto max-w-7xl px-4 py-6 sm:px-6 sm:py-8">
      {globalError && <div role="alert" className="mb-5 flex items-start gap-2 rounded-lg border border-amber-200 bg-amber-50 p-3 text-xs text-amber-900">
        <AlertTriangle className="h-4 w-4 shrink-0" />{globalError}</div>}
      <div className="mb-6"><h1 className="font-display text-xl font-semibold">{tabs.find((tab) => tab.id === activeTab)?.label}</h1>
        <p className="mt-1 text-xs text-slate-500">Manage bank SMS verification, payment alerts and shop operations.</p></div>
      {activeTabContent}
    </main>
  </div>;
}
