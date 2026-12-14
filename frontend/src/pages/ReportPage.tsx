import { Link, useParams } from "react-router-dom";
import { ArrowLeft, DownloadSimple } from "@phosphor-icons/react";
import { api } from "../api";
import { ErrorAlert, SkeletonRows, formatTime, useLoad } from "../components/ui";

export function ReportPage() {
  const { id = "", kind = "summary" } = useParams();
  const { data, error, refresh } = useLoad(() => api.report(id, kind), [id, kind]);
  const title = kind === "failures" ? "Failure report" : "Run report";

  const download = () => {
    if (!data) return;
    const url = URL.createObjectURL(new Blob([data.markdown], { type: "text/markdown" }));
    const a = document.createElement("a");
    a.href = url;
    a.download = `patchproof-run-${id}-${kind}.md`;
    a.click();
    URL.revokeObjectURL(url);
  };

  return (
    <>
      <Link to={`/scans/${id}`} className="back-link"><ArrowLeft size={16} aria-hidden /> Run #{id}</Link>
      <div className="page-head">
        <div>
          <h1>{title}</h1>
          {data && <p className="muted">Written {formatTime(data.createdAt)}</p>}
        </div>
        {data && (
          <button className="btn" onClick={download}><DownloadSimple size={18} aria-hidden /> Markdown</button>
        )}
      </div>
      {error && <ErrorAlert message={error.startsWith("404") ? "This run has no such report." : error} onRetry={refresh} />}
      {!data && !error && <div className="card"><SkeletonRows rows={8} /></div>}
      {/* The server renders the Markdown with raw HTML escaped and unsafe URLs removed. */}
      {data && <article className="card report" dangerouslySetInnerHTML={{ __html: data.html }} />}
    </>
  );
}
