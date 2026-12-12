import { createApp } from 'vue';
import App from './App.vue';
import './styles/datagrip.css';
import { startFwptTelemetry } from './utils/fwptTelemetry';

createApp(App).mount('#app');
startFwptTelemetry();
