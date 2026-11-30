/**
 * ad_cleaner.js
 *
 * Inyectado en el frame principal al terminar la carga (onPageFinished). Oculta los huecos que
 * dejan los anuncios ya bloqueados por red (AdBlockEngine), nada más.
 *
 * Es deliberadamente conservador: la versión anterior ocultaba todo lo que tuviera "banner" o
 * "popup" en la clase y cualquier capa fija con z-index alto (a veces el propio botón de play),
 * reemplazaba window.open (detectable por los anti-adblock) y sacaba target="_blank" de los
 * links: así un link de publicidad puesto encima del player, que el navegador bloquea como
 * ventana nueva (onCreateWindow), pasaba a llevarse la página entera.
 *
 * Los popups no se tocan acá: el WebView ya los bloquea (onCreateWindow devuelve false y
 * window.open devuelve null, como un popup bloqueado en Chrome).
 */
(function castlyAdCleaner() {
    'use strict';

    if (document.getElementById('castly-adblock-style')) return;

    // Solo selectores de redes de anuncios conocidas: nunca clases genéricas que puede usar el player
    const SELECTORS = [
        'ins.adsbygoogle',
        '[id^="google_ads_iframe"]',
        '[id^="div-gpt-ad"]',
        'iframe[src*="doubleclick.net"]',
        'iframe[src*="googlesyndication.com"]',
        'iframe[src*="adnxs.com"]',
        'iframe[src*="amazon-adsystem.com"]',
        'iframe[src*="outbrain.com"]',
        'iframe[src*="taboola.com"]',
        '[id^="taboola-"]',
        '.OUTBRAIN'
    ];

    const style = document.createElement('style');
    style.id = 'castly-adblock-style';
    // textContent y no innerHTML: los sitios con Trusted Types rechazan innerHTML
    style.textContent = SELECTORS.join(',\n') + ' { display: none !important; }';
    (document.head || document.documentElement).appendChild(style);
})();
