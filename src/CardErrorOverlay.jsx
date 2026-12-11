import React, { useEffect, useRef } from 'react'
import { X } from 'lucide-react'

export default function CardErrorOverlay({ message, onRetry, onDismiss }) {
  const retry = useRef(null)
  useEffect(() => {
    const trigger = document.activeElement
    retry.current?.focus()
    return () => { if (trigger?.isConnected) trigger.focus() }
  }, [])

  return <div className="topic-error-overlay">
    <div className="topic-error-popup" role="alertdialog" aria-labelledby="topic-error-title" aria-describedby="topic-error-description"
      onKeyDown={event => { if (event.key === 'Escape') { event.preventDefault(); onDismiss() } }}>
      <button className="icon-button topic-error-close" type="button" aria-label="오류 안내 닫고 입력 수정" onClick={onDismiss}><X size={16} /></button>
      <h3 id="topic-error-title">한 번 더 확인해 주세요</h3>
      <p id="topic-error-description">{message}</p>
      <button className="secondary" type="button" ref={retry} onClick={onRetry}>다시 시도</button>
    </div>
  </div>
}
