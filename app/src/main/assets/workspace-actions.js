(() => {
    if (window.top !== window || !window.LinkCrmActions || window.linkCrmDownload) return;
    const send = (message) => window.LinkCrmActions.postMessage(JSON.stringify(message));
    window.print = () => send({ action: 'print' });

    window.linkCrmDownload = async (url, name) => {
        try {
            const target = new URL(url, location.href);
            if (target.origin !== location.origin) throw new Error('Invalid download origin');
            const response = await fetch(target, { mode: 'same-origin' });
            const limit = 20 * 1024 * 1024;
            if (!response.ok || Number(response.headers.get('content-length')) > limit) throw new Error('Download unavailable');
            const reader = response.body.getReader();
            const chunks = [];
            let size = 0;
            for (;;) {
                const { done, value } = await reader.read();
                if (done) break;
                size += value.byteLength;
                if (size > limit) {
                    await reader.cancel();
                    throw new Error('Download is too large');
                }
                chunks.push(value);
            }
            const file = new Blob(chunks);
            const disposition = response.headers.get('content-disposition') || '';
            const filename = disposition.match(/filename="?([^";]+)"?/i)?.[1];
            const fileReader = new FileReader();
            fileReader.onload = () => send({
                action: 'download',
                name: name || filename || target.pathname.split('/').pop(),
                data: fileReader.result.split(',')[1],
            });
            fileReader.onerror = () => send({ action: 'error' });
            fileReader.readAsDataURL(file);
        } catch {
            send({ action: 'error' });
        }
    };

    // Some exports click a temporary anchor that was never added to the document.
    const clickAnchor = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
        if (this.hasAttribute('download') && this.href.startsWith('blob:')) {
            window.linkCrmDownload(this.href, this.download);
        } else {
            clickAnchor.call(this);
        }
    };

    document.addEventListener('click', (event) => {
        const link = event.target.closest?.('a[download]');
        if (!link || !link.href.startsWith('blob:')) return;
        event.preventDefault();
        window.linkCrmDownload(link.href, link.download);
    }, true);
})();
