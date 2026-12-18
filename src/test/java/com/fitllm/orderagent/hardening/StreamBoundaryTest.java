package com.fitllm.orderagent.hardening;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitllm.orderagent.agent.*;
import com.fitllm.orderagent.common.ConflictException;
import com.fitllm.orderagent.controller.ChatBiController;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StreamBoundaryTest {
    private final ChatBiConversationService service=mock(ChatBiConversationService.class);
    private final ChatBiController controller=new ChatBiController(service,null,null,null,null,null,null,new ObjectMapper(),false);
    private final ChatBiController.AskRequest request=new ChatBiController.AskRequest("q","session");

    @Test void preflightConflictIsRethrownBeforeWriting() {
        var response=new MockHttpServletResponse();
        when(service.ask(anyString(),anyString(),any())).thenThrow(new ConflictException("busy"));
        assertThrows(ConflictException.class,()->controller.stream(request,response));
        assertFalse(response.isCommitted());
        assertEquals(0,response.getContentAsByteArray().length);
    }

    @Test void budgetFailureAfterFirstEventHasAnExplicitCode() throws Exception {
        var response=new MockHttpServletResponse();
        when(service.ask(anyString(),anyString(),any())).thenAnswer(invocation->{
            Consumer<AnalysisTrace.Event> sink=invocation.getArgument(2);
            sink.accept(new AnalysisTrace.Event(1,"开始","ok",1));
            throw new BudgetExceededException("limit","test");
        });
        controller.stream(request,response);
        String body=response.getContentAsString();
        assertTrue(body.contains("event: failure") && body.contains("\"code\":429"),body);
        assertFalse(body.contains("event: result"));
    }

    @Test void clientDisconnectStopsWorkAtNextWrite() throws Exception {
        var response=new MockHttpServletResponse(){
            @Override public PrintWriter getWriter(){
                return new PrintWriter(new OutputStream(){
                    @Override public void write(int b) throws IOException {throw new IOException("closed");}
                });
            }
        };
        when(service.ask(anyString(),anyString(),any())).thenAnswer(invocation->{
            Consumer<AnalysisTrace.Event> sink=invocation.getArgument(2);
            sink.accept(new AnalysisTrace.Event(1,"开始","ok",1));
            return fail("不应继续调用模型");
        });
        controller.stream(request,response);
        verify(service).ask(anyString(),anyString(),any());
    }
}
