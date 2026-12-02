package quickfix;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import quickfix.field.BeginSeqNo;
import quickfix.field.EncryptMethod;
import quickfix.field.EndSeqNo;
import quickfix.field.GapFillFlag;
import quickfix.field.Headline;
import quickfix.field.HeartBtInt;
import quickfix.field.MsgSeqNum;
import quickfix.field.MsgType;
import quickfix.field.NewSeqNo;
import quickfix.field.OrigSendingTime;
import quickfix.field.PossDupFlag;
import quickfix.field.ResetSeqNumFlag;
import quickfix.field.SenderCompID;
import quickfix.field.SendingTime;
import quickfix.field.TargetCompID;
import quickfix.fix44.Logon;
import quickfix.fix44.News;
import quickfix.fix44.SequenceReset;
import quickfix.test.util.ReflectionUtil;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that a session recovers cleanly after a disconnect: sequence numbers survive a
 * reconnect, gaps are detected and filled via ResendRequest, and a Logon with
 * ResetSeqNumFlag=Y starts both sides from sequence number 1.
 */
public class SessionRecoveryTest {

    private static final SessionID SESSION_ID = new SessionID(FixVersions.BEGINSTRING_FIX44, "SENDER", "TARGET");

    private MockSystemTimeSource timeSource;
    private UnitTestApplication application;
    private Session session;

    @Before
    public void setUp() {
        timeSource = new MockSystemTimeSource(System.currentTimeMillis());
        SystemTime.setTimeSource(timeSource);
        application = new UnitTestApplication();
    }

    @After
    public void tearDown() throws Exception {
        if (session != null) {
            session.close();
        }
        SystemTime.setTimeSource(null);
    }

    @Test
    public void testAcceptorReconnectAfterDisconnectResumesSequenceNumbers() throws Exception {
        session = createSession(false);
        final RecordingResponder firstConnection = connect();
        receiveLogon(1, false);
        session.next(createNews(2, false));
        assertTrue(session.isLoggedOn());

        session.disconnect("Overnight network outage", false);

        assertTrue(firstConnection.disconnectCalled);
        assertFalse(session.isLoggedOn());
        assertFalse(session.hasResponder());
        assertEquals(3, session.getExpectedTargetNum());
        assertEquals(2, session.getExpectedSenderNum());

        final RecordingResponder secondConnection = connect();
        receiveLogon(3, false);

        assertTrue(session.isLoggedOn());
        final Message logonResponse = secondConnection.lastMessage();
        assertEquals(MsgType.LOGON, logonResponse.getHeader().getString(MsgType.FIELD));
        assertEquals(2, logonResponse.getHeader().getInt(MsgSeqNum.FIELD));
        assertFalse(logonResponse.isSetField(ResetSeqNumFlag.FIELD));
        assertNull(secondConnection.findFirst(MsgType.RESEND_REQUEST));
        assertEquals(4, session.getExpectedTargetNum());
        assertEquals(2, application.logonSessions.size());
        assertEquals(1, application.logoutSessions.size());
    }

    @Test
    public void testInitiatorReconnectAfterDisconnectSendsLogonWithNextSequenceNumber() throws Exception {
        session = createSession(true);
        session.logon();
        final RecordingResponder firstConnection = connect();
        session.next();
        assertEquals(1, firstConnection.lastMessage().getHeader().getInt(MsgSeqNum.FIELD));
        receiveLogon(1, false);
        assertTrue(session.isLoggedOn());

        session.disconnect("Overnight network outage", false);
        assertFalse(session.isLoggedOn());

        // wait out the reconnect interval before the initiator retries the logon
        timeSource.increment(10_000L);
        final RecordingResponder secondConnection = connect();
        session.next();

        final Message logonRequest = secondConnection.lastMessage();
        assertEquals(MsgType.LOGON, logonRequest.getHeader().getString(MsgType.FIELD));
        assertEquals(2, logonRequest.getHeader().getInt(MsgSeqNum.FIELD));
        assertFalse(logonRequest.isSetField(ResetSeqNumFlag.FIELD));

        receiveLogon(2, false);
        assertTrue(session.isLoggedOn());
        assertEquals(3, session.getExpectedTargetNum());
        assertEquals(3, session.getExpectedSenderNum());
    }

    @Test
    public void testGapDetectedOnLogonAfterReconnectTriggersResendRequest() throws Exception {
        session = createSession(false);
        connect();
        receiveLogon(1, false);
        session.disconnect("Overnight network outage", false);

        // counterparty sent messages 2-4 while we were disconnected
        final RecordingResponder secondConnection = connect();
        receiveLogon(5, false);

        assertTrue(session.isLoggedOn());
        final Message resendRequest = secondConnection.findFirst(MsgType.RESEND_REQUEST);
        assertNotNull("Expected a ResendRequest for the missed messages", resendRequest);
        assertEquals(2, resendRequest.getInt(BeginSeqNo.FIELD));
        assertEquals(0, resendRequest.getInt(EndSeqNo.FIELD));
        assertEquals(2, session.getExpectedTargetNum());

        session.next(createNews(2, true));
        session.next(createNews(3, true));
        session.next(createGapFill(4, 5));

        assertEquals(2, application.fromAppMessages.size());
        assertEquals(6, session.getExpectedTargetNum());
        assertFalse(getSessionState().isResendRequested());
    }

    @Test
    public void testSequenceGapDuringSessionTriggersResendRequestAndRecovers() throws Exception {
        session = createSession(false);
        final RecordingResponder responder = connect();
        receiveLogon(1, false);
        session.next(createNews(2, false));

        // messages 3 and 4 are lost; 5 arrives
        session.next(createNews(5, false));

        final Message resendRequest = responder.lastMessage();
        assertEquals(MsgType.RESEND_REQUEST, resendRequest.getHeader().getString(MsgType.FIELD));
        assertEquals(3, resendRequest.getInt(BeginSeqNo.FIELD));
        assertEquals(0, resendRequest.getInt(EndSeqNo.FIELD));
        assertEquals(1, application.fromAppMessages.size());
        assertEquals(3, session.getExpectedTargetNum());

        session.next(createNews(3, true));
        session.next(createNews(4, true));

        assertEquals(4, application.fromAppMessages.size());
        for (int i = 0; i < 4; i++) {
            assertEquals(i + 2, application.fromAppMessages.get(i).getHeader().getInt(MsgSeqNum.FIELD));
        }
        assertEquals(6, session.getExpectedTargetNum());
        assertFalse(getSessionState().isResendRequested());
        assertTrue(session.isLoggedOn());
    }

    @Test
    public void testLogonWithResetSeqNumFlagResetsSequenceNumbers() throws Exception {
        session = createSession(false);
        connect();
        receiveLogon(1, false);
        session.setNextSenderMsgSeqNum(100);
        session.setNextTargetMsgSeqNum(50);
        session.disconnect("End of trading day", false);

        final RecordingResponder secondConnection = connect();
        receiveLogon(1, true);

        assertTrue(session.isLoggedOn());
        final Message logonResponse = secondConnection.lastMessage();
        assertEquals(MsgType.LOGON, logonResponse.getHeader().getString(MsgType.FIELD));
        assertEquals(1, logonResponse.getHeader().getInt(MsgSeqNum.FIELD));
        assertTrue(logonResponse.getBoolean(ResetSeqNumFlag.FIELD));
        assertNull(secondConnection.findFirst(MsgType.RESEND_REQUEST));
        assertNull(secondConnection.findFirst(MsgType.LOGOUT));
        assertEquals(2, session.getExpectedTargetNum());
        assertEquals(2, session.getExpectedSenderNum());
    }

    private Session createSession(boolean isInitiator) {
        return SessionFactoryTestSupport.createSession(SESSION_ID, application, isInitiator, false, true);
    }

    private RecordingResponder connect() {
        final RecordingResponder responder = new RecordingResponder();
        session.setResponder(responder);
        return responder;
    }

    private SessionState getSessionState() throws Exception {
        return ReflectionUtil.getField(session, "state", SessionState.class);
    }

    private void receiveLogon(int sequence, boolean resetSeqNum) throws Exception {
        final Logon logon = new Logon();
        setUpHeader(logon, sequence);
        logon.setInt(HeartBtInt.FIELD, 30);
        logon.setInt(EncryptMethod.FIELD, EncryptMethod.NONE_OTHER);
        if (resetSeqNum) {
            logon.setBoolean(ResetSeqNumFlag.FIELD, true);
        }
        session.next(logon);
    }

    private News createNews(int sequence, boolean possDup) {
        final News news = new News(new Headline("Headline " + sequence));
        setUpHeader(news, sequence);
        if (possDup) {
            markPossDup(news);
        }
        return news;
    }

    private SequenceReset createGapFill(int sequence, int newSeqNo) {
        final SequenceReset gapFill = new SequenceReset();
        setUpHeader(gapFill, sequence);
        markPossDup(gapFill);
        gapFill.setBoolean(GapFillFlag.FIELD, true);
        gapFill.setInt(NewSeqNo.FIELD, newSeqNo);
        return gapFill;
    }

    private void setUpHeader(Message message, int sequence) {
        message.getHeader().setString(SenderCompID.FIELD, SESSION_ID.getTargetCompID());
        message.getHeader().setString(TargetCompID.FIELD, SESSION_ID.getSenderCompID());
        message.getHeader().setInt(MsgSeqNum.FIELD, sequence);
        message.getHeader().setField(new SendingTime(SystemTime.getLocalDateTime()));
    }

    private void markPossDup(Message message) {
        message.getHeader().setBoolean(PossDupFlag.FIELD, true);
        message.getHeader().setField(new OrigSendingTime(SystemTime.getLocalDateTime().minusMinutes(1)));
    }

    private static class RecordingResponder implements Responder {
        private final List<String> sentMessages = new ArrayList<>();
        private boolean disconnectCalled;

        @Override
        public boolean send(String data) {
            sentMessages.add(data);
            return true;
        }

        @Override
        public String getRemoteAddress() {
            return null;
        }

        @Override
        public void disconnect() {
            disconnectCalled = true;
        }

        Message lastMessage() throws InvalidMessage {
            assertFalse("No messages were sent", sentMessages.isEmpty());
            return new Message(sentMessages.get(sentMessages.size() - 1));
        }

        Message findFirst(String msgType) throws Exception {
            for (String data : sentMessages) {
                final Message message = new Message(data);
                if (msgType.equals(message.getHeader().getString(MsgType.FIELD))) {
                    return message;
                }
            }
            return null;
        }
    }
}
