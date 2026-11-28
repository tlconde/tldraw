// Show this notice inside the frame that received the file. Native WebChromeClient
// cannot identify the frame that requested a JavaScript alert.
(message) => {
    const dialog = document.createElement('dialog')
    const explanation = document.createElement('p')
    explanation.textContent = message
    dialog.setAttribute('role', 'alertdialog')
    dialog.setAttribute('aria-label', message)
    const dismiss = document.createElement('button')
    dismiss.textContent = 'OK'
    dismiss.addEventListener('click', () => dialog.close())
    dialog.addEventListener('close', () => dialog.remove(), { once: true })
    dialog.append(explanation, dismiss)
    document.body.append(dialog)
    dialog.showModal()
}
