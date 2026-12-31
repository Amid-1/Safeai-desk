-- SafeAI-Desk/infra/account/lifecycle.sql
-- Полная схема после V118, без отключения триггеров. Только новый тестовый контейнер.
DO $$
DECLARE
 org uuid:=gen_random_uuid(); u uuid:=gen_random_uuid(); s uuid:=gen_random_uuid();
 r uuid:=gen_random_uuid(); b uuid:=gen_random_uuid(); q uuid:=gen_random_uuid(); pv uuid:=gen_random_uuid();
 actor uuid; action text:=gen_random_uuid()::text; body text;
BEGIN
 IF current_database()<>'safeai_r6_disposable' OR EXISTS(SELECT FROM account_guard.plan)
 OR NOT EXISTS(SELECT FROM public.flyway_schema_history WHERE version='118' AND success)
 THEN RAISE EXCEPTION 'Disposable V118 only'; END IF;
 INSERT INTO public.organizations(id,name,normalized_name,enabled,created_at,updated_at)
 VALUES(org,'R6 '||org,public.normalize_organization_name('R6 '||org),true,now(),now());
 FOREACH actor IN ARRAY ARRAY[u,s,r] LOOP
  INSERT INTO public.users(id,organization_id,email,password_hash,enabled,token_version,created_at,updated_at)
  VALUES(actor,org,actor||'@example.test','encoded-password',true,1,now(),now());
  INSERT INTO public.user_roles(user_id,role_id) SELECT actor,id FROM public.roles
    WHERE name=CASE WHEN actor=r THEN 'USER' ELSE 'ADMIN' END;
  INSERT INTO account_guard.identity_map(tenant,actor,issuer,sub) VALUES(org,actor,'https://identity.invalid/realms/r6',gen_random_uuid());
 END LOOP;
 INSERT INTO public.refresh_tokens(id,user_id,token_hash,token_family_id,expires_at,created_at,issued_token_version,
     issued_organization_auth_version,family_created_at,family_expires_at)
 SELECT gen_random_uuid(),id,encode(sha256(uuid_send(id)),'hex'),gen_random_uuid(),now()+interval '1 hour',now(),1,0,
 now(),now()+interval '1 day' FROM public.users WHERE id IN (u,s);
 INSERT INTO public.knowledge_bases(id,organization_id,name,visibility,created_by_user_id) VALUES(b,org,'R6 Base','MEMBERS',u);
 INSERT INTO public.knowledge_base_memberships(id,organization_id,knowledge_base_id,user_id,access_level)
 VALUES(gen_random_uuid(),org,b,u,'OWNER'),(gen_random_uuid(),org,b,s,'VIEWER');
 INSERT INTO public.erasure_review_authorities_v105(organization_id,user_id,authority,enabled) VALUES(org,r,'REVIEW',true);
 INSERT INTO public.erasure_review_actor_keys_v105(key_id,secret) VALUES(1,decode(repeat('11',32),'hex'));
 INSERT INTO public.erasure_previews_v103(id,organization_id,requester_user_id,resource_type,resource_id,operation,scope,
 resource_version,preview_digest,expires_at)
 VALUES(pv,org,u,'USER_ACCOUNT',u,'DELETE_ACCOUNT','PERSONAL_DATA_AND_ACCESS',0,repeat('a',64),now()+interval '10 minutes');
 INSERT INTO public.erasure_requests_v103(id,organization_id,requested_by_user_id,resource_type,resource_id,operation,scope,
 reason_code,preview_id,preview_digest,expected_resource_version,idempotency_key,request_digest)
 VALUES(q,org,u,'USER_ACCOUNT',u,'DELETE_ACCOUNT','PERSONAL_DATA_AND_ACCESS','SELF_REQUEST',pv,repeat('a',64),0,
 gen_random_uuid()::text,repeat('b',64));
 UPDATE public.erasure_requests_v103 SET state='SUBMITTED',version=1,submitted_at=now(),submit_key=gen_random_uuid()::text WHERE id=q;
 -- HMAC-SHA256 тестового ключа 0x11 × 32 по контракту V105.
 body:=concat_ws('|','v1',txid_current(),r,org,q,'APPROVED_REVIEW_ONLY',1,action);
 PERFORM set_config('safeai.erasure.review.actor_proof_v105',encode(sha256(decode(repeat('4d',32)||repeat('5c',32),'hex')||
 sha256(decode(repeat('27',32)||repeat('36',32),'hex')||convert_to(body,'UTF8'))),'hex'),true);
 UPDATE public.erasure_reviews_v105 SET review_state='APPROVED_REVIEW_ONLY',review_version=1,
 last_event_code='APPROVED_REVIEW_ONLY',updated_by_user_id=r,updated_at=now(),last_key=action,reason_code='VERIFIED_OWNER_REQUEST'
 WHERE request_id=q;
 INSERT INTO account_guard.activation(deployment,issuer,key_version) VALUES(gen_random_uuid(),'https://identity.invalid/realms/r6',1);
END $$;
