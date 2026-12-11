import React, { useEffect, useRef } from 'react'

export default function CardErrorOverlay({ onDismiss }) {
  const popup = useRef(null)
  useEffect(() => {
    const trigger = document.activeElement
    popup.current?.focus()
    return () => { if (trigger?.isConnected) trigger.focus() }
  }, [])

  return <div className="topic-error-overlay" onClick={onDismiss}>
    <div className="topic-error-popup" role="alertdialog" aria-labelledby="topic-error-description" ref={popup} tabIndex={-1}
      onKeyDown={event => { if (event.key === 'Escape') { event.preventDefault(); onDismiss() } }}>
      <p id="topic-error-description" style={{ margin: 0, textAlign: 'center' }}>연관된 단어 개수가 적습니다</p>
    </div>
  </div>
}
