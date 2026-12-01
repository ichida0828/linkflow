import React from 'react';
import ReactDOM from 'react-dom/client';
import { App } from './App';
import { EdgeDropApp } from './EdgeDropApp';
import './styles.css';

const params = new URLSearchParams(window.location.search);
const isEdgeDrop = params.get('mode') === 'edge-drop';

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>{isEdgeDrop ? <EdgeDropApp /> : <App />}</React.StrictMode>
);
