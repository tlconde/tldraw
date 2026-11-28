// Keep the system file, photo, and camera pickers. Inspect browser File snapshots
// before the board receives a selection, pasted files, or a drop.
(showNotice) => {
    const limit = 100 * 1024 * 1024
    const oversized = files => files && Array.from(files).some(file => file.size > limit)
    const notify = () => showNotice('Files larger than 100 MiB cannot be imported.')

    // Boards may click a detached input, whose events never bubble to window.
    const descriptor = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'files')
    function clearOversized(input) {
        if (!oversized(descriptor.get.call(input))) return false
        input.value = ''
        notify()
        return true
    }
    Object.defineProperty(HTMLInputElement.prototype, 'files', {
        ...descriptor,
        get() {
            clearOversized(this)
            return descriptor.get.call(this)
        },
    })
    function guard(event) {
        const target = event.composedPath()[0]
        const transfer = event.clipboardData || event.dataTransfer
        if (oversized(transfer?.files)) {
            notify()
        } else if (!(target instanceof HTMLInputElement && clearOversized(target))) {
            return
        }
        event.preventDefault()
        event.stopImmediatePropagation()
    }
    for (const event of ['input', 'change', 'paste', 'drop']) {
        window.addEventListener(event, guard, true)
    }
}
