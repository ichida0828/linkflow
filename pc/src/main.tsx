import React from 'react';
import ReactDOM from 'react-dom/client';
import { App } from './App';
import { EdgeDropApp } from './EdgeDropApp';
import { LaserApp } from './LaserApp';
import { SeamlessCursorOverlay } from './SeamlessCursorOverlay';
import './styles.css';

const params = new URLSearchParams(window.location.search);
const mode = params.get('mode');
const side = params.get('side') === 'left' ? 'left' : 'right';

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    {mode === 'edge-drop' ? (
      <EdgeDropApp />
    ) : mode === 'laser' ? (
      <LaserApp />
    ) : mode === 'seamless-cursor' ? (
      <SeamlessCursorOverlay side={side} />
    ) : (
      <App />
    )}
  </React.StrictMode>
);
