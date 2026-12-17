import { createRoot } from 'react-dom/client';
import { Plans } from './Plans.tsx';
import { Setup } from './Setup.tsx';
import './app.css';

const root = document.getElementById('app')!;
createRoot(root).render(root.dataset.page === 'setup' ? <Setup /> : <Plans />);
