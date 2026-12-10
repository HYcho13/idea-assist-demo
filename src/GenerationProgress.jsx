export default function GenerationProgress({ mode }) {
  return <div className="generation-progress">
    <div role="status" aria-label="AI 응답을 기다리고 있어요.">
      <span className="generation-spinner" aria-hidden="true" />
    </div>
    {mode === 'cloud' && <p className="waiting-note">취소해도 이미 처리된 요청에는 비용이 발생할 수 있어요.</p>}
  </div>
}

// 팀 서버가 보내 주는 생성 중인 글. 글자가 늘어날 때마다 다시 그려진다.
export function StreamPreview({ partial }) {
  return <article className="stream-preview" aria-live="polite" aria-busy="true">
    {partial.title && <h3>{partial.title}</h3>}
    <p>{partial.content}<span className="stream-caret" aria-hidden="true" /></p>
  </article>
}
