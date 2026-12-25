package app.recordkit.rel;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

// 통화가 끝난 뒤 몇 초 있다가(통화 기록이 써진 뒤) 새 통화를 읽고 보낸다.
// 15분마다: 놓친 통화 읽기·못 보낸 것 다시 보내기·지운 질문 알림 다시 띄우기·새 버전 알림(업무 기록 SyncJob과 같은 몫).
public class CallJob extends JobService {
    // 작업 번호: 관계 기록 앱은 예전 그대로 1·2·3, 라이프 RPG는 업무 기록 작업(1·2)과 안 겹치게 7401~
    private static int id(Context c, int n) { return (Rel.STANDALONE.equals(c.getPackageName()) ? 0 : 7400) + n; }
    private static final int SOON = 1, PERIODIC = 2, RETRY = 3, REC_SCAN = 4, REC_UP = 5;
    private static final long[] REC_WAIT_MS = {60_000, 180_000, 600_000, 900_000}; // [올림]을 누르고 약 1·4·14·29분에 녹음 파일 찾기

    // 통화 녹음 찾기(Rec): n번째 시도를 그만큼 뒤에
    static void recScan(Context c, int n) {
        if (n >= REC_WAIT_MS.length) return;
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        android.os.PersistableBundle x = new android.os.PersistableBundle();
        x.putInt("try", n);
        JobInfo.Builder b = new JobInfo.Builder(id(c, REC_SCAN), new ComponentName(c, Rel.cls(c, CallJob.class)))
                .setMinimumLatency(REC_WAIT_MS[n])
                .setOverrideDeadline(REC_WAIT_MS[n] + 120_000)
                .setExtras(x);
        try { js.schedule(b.build()); } catch (Exception ignored) {}
    }

    // 통화 녹음 올리기(Rec): 인터넷이 되면. 못 하면 점점 늦게 다시
    static void recUpload(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        JobInfo.Builder b = new JobInfo.Builder(id(c, REC_UP), new ComponentName(c, Rel.cls(c, CallJob.class)))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true);
        try { js.schedule(b.build()); } catch (Exception ignored) {}
    }

    // 통화가 끝났을 때
    static void soon(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        JobInfo.Builder b = new JobInfo.Builder(id(c, SOON), new ComponentName(c, Rel.cls(c, CallJob.class)))
                .setMinimumLatency(4_000)
                .setOverrideDeadline(60_000);
        try { js.schedule(b.build()); } catch (Exception ignored) {}
    }

    // 못 보낸 게 있을 때: 인터넷이 되면 다시
    static void retry(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        JobInfo.Builder b = new JobInfo.Builder(id(c, RETRY), new ComponentName(c, Rel.cls(c, CallJob.class)))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .setPersisted(true);
        try { js.schedule(b.build()); } catch (Exception ignored) {}
    }

    static void schedulePeriodic(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null || js.getPendingJob(id(c, PERIODIC)) != null) return;
        JobInfo.Builder b = new JobInfo.Builder(id(c, PERIODIC), new ComponentName(c, Rel.cls(c, CallJob.class)))
                .setPeriodic(15 * 60_000L)
                .setPersisted(true);
        try { js.schedule(b.build()); } catch (Exception ignored) {}
    }

    /** 앱마다 더 할 일(관계 기록 앱: 새 버전 알림) */
    protected void afterPeriodic(Context c) {}

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            Context c = getApplicationContext();
            int job = params.getJobId();
            if (job == id(c, REC_SCAN)) {
                boolean more = Rec.scan(c);
                jobFinished(params, false);
                if (more) recScan(c, params.getExtras().getInt("try", 0) + 1);
                return;
            }
            if (job == id(c, REC_UP)) {
                jobFinished(params, !Rec.uploadAll(c));
                return;
            }
            Calls.run(c);
            boolean left = Store.get(c).outbox().length() > 0;
            if (params.getJobId() == id(c, PERIODIC)) {
                Calls.repost(c);
                if (Rec.waiting(c)) Rec.scan(c); // 30분 안에 못 찾은 녹음은 여기서 거두고 알린다
                if (Rec.hasQueue(c)) recUpload(c); // 못 올린 통화 녹음
                afterPeriodic(c); // 관계 기록 앱: 새 버전이면 알림
            }
            if (left && params.getJobId() != id(c, RETRY)) retry(c);
            jobFinished(params, left && params.getJobId() == id(c, RETRY));
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return true; }
}
