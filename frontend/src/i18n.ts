import { useEffect, useState } from 'react'

// Two languages and a handful of strings, so a plain dictionary. Swap for a
// library once there are real screens to translate.

export type Lang = 'ro' | 'en'

const en = {
  pitchTitle: 'Waybills, pickups and tracking in one place.',
  pitchBody: 'Create shipments for your business, print labels and follow every parcel until it is delivered.',
  signInTitle: 'Sign in',
  signInBody: 'Sign in with the email address of your Waybill account.',
  signInButton: 'Sign in',
  newAccount: 'New to Waybill? You can create an account on the next screen.',
  loginError: 'Sign in did not complete. Please try again.',
  loading: 'Loading...',
  loadError: 'The service is not responding right now. Please try again in a moment.',
  rateLimited: 'Too many requests from your network. Please wait a few seconds and try again.',
  retry: 'Try again',
  welcome: 'Welcome',
  accountTitle: 'Your account',
  name: 'Name',
  email: 'Email',
  emailVerified: 'Email confirmed',
  accountId: 'Account ID',
  yes: 'Yes',
  no: 'No',
  signOut: 'Sign out',
  language: 'Language',
}

const ro: typeof en = {
  pitchTitle: 'AWB-uri, ridicări și urmărire, într-un singur loc.',
  pitchBody: 'Creați expedieri pentru firma dumneavoastră, tipăriți etichete și urmăriți fiecare colet până la livrare.',
  signInTitle: 'Autentificare',
  signInBody: 'Intrați în cont cu adresa de email a contului Waybill.',
  signInButton: 'Intrați în cont',
  newAccount: 'Nu aveți cont? Îl puteți crea în pasul următor.',
  loginError: 'Autentificarea nu s-a finalizat. Încercați din nou.',
  loading: 'Se încarcă...',
  loadError: 'Serviciul nu răspunde momentan. Încercați din nou în câteva momente.',
  rateLimited: 'Prea multe cereri din rețeaua dumneavoastră. Așteptați câteva secunde și încercați din nou.',
  retry: 'Încercați din nou',
  welcome: 'Bun venit',
  accountTitle: 'Contul dumneavoastră',
  name: 'Nume',
  email: 'Email',
  emailVerified: 'Email confirmat',
  accountId: 'ID cont',
  yes: 'Da',
  no: 'Nu',
  signOut: 'Ieșire din cont',
  language: 'Limba',
}

export type Strings = typeof en

const strings: Record<Lang, Strings> = { ro, en }

const STORAGE_KEY = 'awb.lang'

// Romanian unless the visitor picked English before. Storage can be blocked
// (private windows, strict settings), which just means no remembered choice.
function initialLang(): Lang {
  try {
    return localStorage.getItem(STORAGE_KEY) === 'en' ? 'en' : 'ro'
  } catch {
    return 'ro'
  }
}

export function useLang(): [Lang, Strings, (lang: Lang) => void] {
  const [lang, setLang] = useState<Lang>(initialLang)
  useEffect(() => {
    document.documentElement.lang = lang
  }, [lang])
  const choose = (next: Lang) => {
    try {
      localStorage.setItem(STORAGE_KEY, next)
    } catch {
      // Not remembered, still switches for this visit.
    }
    setLang(next)
  }
  return [lang, strings[lang], choose]
}
