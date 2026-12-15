// Copies the web app (src/ includes Leaflet in src/lib) into www/.
import { cpSync, rmSync, mkdirSync, existsSync } from 'node:fs';
rmSync('www', { recursive: true, force: true });
mkdirSync('www', { recursive: true });
cpSync('src', 'www', { recursive: true });
if (existsSync('node_modules/leaflet/dist/leaflet.js')) {
  mkdirSync('www/lib', { recursive: true });
  cpSync('node_modules/leaflet/dist/leaflet.js', 'www/lib/leaflet.js');
}
console.log('Built www/');
