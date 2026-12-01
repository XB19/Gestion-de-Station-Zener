// Mode du serveur (central ou application d'une station) et, pour une station, état de la licence
// et de la synchronisation avec le central. Lu sans connexion (/api/node).
import { useEffect, useState } from 'react';
import { api } from './client.js';

let cache = null;
const listeners = new Set();

async function load() {
  try {
    cache = await api('/node');
    listeners.forEach((fn) => fn(cache));
  } catch {
    // serveur injoignable : on garde le dernier état connu
  }
}

let timer = null;

export function useNode() {
  const [node, setNode] = useState(cache);
  useEffect(() => {
    listeners.add(setNode);
    if (!cache) load();
    if (!timer) {
      timer = setInterval(() => {
        if (cache?.mode === 'station') load();
      }, 8000);
    }
    return () => listeners.delete(setNode);
  }, []);
  return node;
}

export const isStationApp = (node) => node?.mode === 'station';
